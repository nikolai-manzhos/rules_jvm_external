// Copyright 2025 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.github.bazelbuild.rules_jvm_external.resolver.gradle.plugin;

import static com.github.bazelbuild.rules_jvm_external.resolver.PackagingMappings.mapPackagingToExtension;

import com.github.bazelbuild.rules_jvm_external.Coordinates;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleDependency;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleDependencyImpl;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleDependencyModel;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleDependencyModelImpl;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleResolvedArtifact;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleResolvedArtifactImpl;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleResolvedDependency;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleResolvedDependencyImpl;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleUnresolvedDependency;
import com.github.bazelbuild.rules_jvm_external.resolver.gradle.models.GradleUnresolvedDependencyImpl;
import com.google.common.collect.Streams;
import com.google.common.io.Files;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ArtifactView;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.DependencyArtifact;
import org.gradle.api.artifacts.ModuleDependency;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentSelector;
import org.gradle.api.artifacts.query.ArtifactResolutionQuery;
import org.gradle.api.artifacts.result.ArtifactResolutionResult;
import org.gradle.api.artifacts.result.ArtifactResult;
import org.gradle.api.artifacts.result.ComponentArtifactsResult;
import org.gradle.api.artifacts.result.ComponentSelectionReason;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolutionResult;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.Category;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.maven.MavenModule;
import org.gradle.maven.MavenPomArtifact;
import org.gradle.tooling.provider.model.ToolingModelBuilder;

/**
 * GradleDependencyModelBuilder implenents the core functionality as part of a plugin to resolve the
 * dependency graph, fetch and associate relevant artifacts, track unresolved dependencies, report
 * any failures and the final tooling model back to the resolver
 */
public class GradleDependencyModelBuilder implements ToolingModelBuilder {

  private static final Attribute<String> KOTLIN_PLATFORM_TYPE_ATTRIBUTE =
      Attribute.of("org.jetbrains.kotlin.platform.type", String.class);
  private static final Attribute<String> KOTLIN_NATIVE_TARGET_ATTRIBUTE =
      Attribute.of("org.jetbrains.kotlin.native.target", String.class);

  private static final List<String> KOTLIN_NATIVE_TARGETS =
      List.of(
          "android_arm32",
          "android_arm64",
          "android_x64",
          "android_x86",
          "ios_arm64",
          "ios_simulator_arm64",
          "ios_x64",
          "linux_arm64",
          "linux_x64",
          "macos_arm64",
          "macos_x64",
          "mingw_x64",
          "tvos_arm64",
          "tvos_simulator_arm64",
          "tvos_x64",
          "watchos_arm32",
          "watchos_arm64",
          "watchos_device_arm64",
          "watchos_simulator_arm64",
          "watchos_x64",
          "watchos_x86");

  @Override
  public boolean canBuild(String modelName) {
    return modelName.equals(GradleDependencyModel.class.getName());
  }

  @Override
  public Object buildAll(String modelName, Project project) {
    GradleDependencyModel gradleDependencyModel = new GradleDependencyModelImpl();
    Configuration runtimeClasspathCfg = project.getConfigurations().getByName("runtimeClasspath");

    List<GradleDependency> declaredDeps = collectDeclaredDependencies(runtimeClasspathCfg);
    // This stores the mapping between coordinates to the GradleResolvedDependency interface
    // which contains the resolved dependency information from the tooling API, additionally it'll
    // also
    // be used to attach the actual artifacts later
    ConcurrentHashMap<Coordinates, GradleResolvedDependency>
        coordinatesGradleResolvedDependencyMap = new ConcurrentHashMap<>();
    LinkedHashMap<String, GradleResolvedDependency> rootsByKey = new LinkedHashMap<>();
    List<GradleUnresolvedDependency> unresolvedDependencies = new ArrayList<>();

    List<Configuration> configurationsToResolve = new ArrayList<>();
    configurationsToResolve.add(runtimeClasspathCfg);
    configurationsToResolve.addAll(createSupplementalKmpConfigurations(project, runtimeClasspathCfg));

    for (Configuration configuration : configurationsToResolve) {
      mergeRoots(
          rootsByKey,
          collectResolvedDependencies(configuration, coordinatesGradleResolvedDependencyMap));
      if (configuration.equals(runtimeClasspathCfg)) {
        unresolvedDependencies.addAll(getUnresolvedDependencies(configuration));
      }
    }

    List<GradleResolvedDependency> roots = new ArrayList<>(rootsByKey.values());
    collectAllResolvedArtifacts(project, configurationsToResolve, roots, coordinatesGradleResolvedDependencyMap, declaredDeps);
    gradleDependencyModel.getResolvedDependencies().addAll(roots);
    gradleDependencyModel
        .getUnresolvedDependencies()
        .addAll(deduplicateUnresolvedDependencies(unresolvedDependencies));
    return gradleDependencyModel;
  }

  private void mergeRoots(
      Map<String, GradleResolvedDependency> rootsByKey, List<GradleResolvedDependency> roots) {
    for (GradleResolvedDependency root : roots) {
      rootsByKey.putIfAbsent(makeDependencyKey(root), root);
    }
  }

  private List<GradleUnresolvedDependency> deduplicateUnresolvedDependencies(
      List<GradleUnresolvedDependency> unresolvedDependencies) {
    LinkedHashMap<String, GradleUnresolvedDependency> deduped = new LinkedHashMap<>();
    for (GradleUnresolvedDependency unresolved : unresolvedDependencies) {
      String key =
          unresolved.getGroup()
              + ":"
              + unresolved.getName()
              + ":"
              + unresolved.getVersion()
              + ":"
              + unresolved.getFailureReason();
      deduped.putIfAbsent(key, unresolved);
    }
    return new ArrayList<>(deduped.values());
  }

  private List<Configuration> createSupplementalKmpConfigurations(
      Project project, Configuration baseConfiguration) {
    List<Configuration> configurations = new ArrayList<>();

    configurations.add(
        createDetachedConfiguration(
            project,
            baseConfiguration,
            attrs -> {
              attrs.attribute(
                  Category.CATEGORY_ATTRIBUTE,
                  project.getObjects().named(Category.class, Category.LIBRARY));
              attrs.attribute(
                  Usage.USAGE_ATTRIBUTE,
                  project.getObjects().named(Usage.class, "kotlin-api"));
              attrs.attribute(KOTLIN_PLATFORM_TYPE_ATTRIBUTE, "common");
            }));

    configurations.add(
        createDetachedConfiguration(
            project,
            baseConfiguration,
            attrs -> {
              attrs.attribute(
                  Category.CATEGORY_ATTRIBUTE,
                  project.getObjects().named(Category.class, Category.LIBRARY));
              attrs.attribute(
                  Usage.USAGE_ATTRIBUTE,
                  project.getObjects().named(Usage.class, Usage.JAVA_RUNTIME));
              attrs.attribute(KOTLIN_PLATFORM_TYPE_ATTRIBUTE, "androidJvm");
              attrs.attribute(
                  LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                  project.getObjects().named(LibraryElements.class, "aar"));
            }));

    configurations.add(
        createDetachedConfiguration(
            project,
            baseConfiguration,
            attrs -> {
              attrs.attribute(
                  Category.CATEGORY_ATTRIBUTE,
                  project.getObjects().named(Category.class, Category.LIBRARY));
              attrs.attribute(
                  Usage.USAGE_ATTRIBUTE,
                  project.getObjects().named(Usage.class, "kotlin-runtime"));
              attrs.attribute(KOTLIN_PLATFORM_TYPE_ATTRIBUTE, "js");
            }));

    configurations.add(
        createDetachedConfiguration(
            project,
            baseConfiguration,
            attrs -> {
              attrs.attribute(
                  Category.CATEGORY_ATTRIBUTE,
                  project.getObjects().named(Category.class, Category.LIBRARY));
              attrs.attribute(
                  Usage.USAGE_ATTRIBUTE,
                  project.getObjects().named(Usage.class, "kotlin-runtime"));
              attrs.attribute(KOTLIN_PLATFORM_TYPE_ATTRIBUTE, "wasm");
            }));

    for (String nativeTarget : KOTLIN_NATIVE_TARGETS) {
      configurations.add(
          createDetachedConfiguration(
              project,
              baseConfiguration,
              attrs -> {
                attrs.attribute(
                    Category.CATEGORY_ATTRIBUTE,
                    project.getObjects().named(Category.class, Category.LIBRARY));
                attrs.attribute(
                    Usage.USAGE_ATTRIBUTE,
                    project.getObjects().named(Usage.class, "kotlin-api"));
                attrs.attribute(KOTLIN_PLATFORM_TYPE_ATTRIBUTE, "native");
                attrs.attribute(KOTLIN_NATIVE_TARGET_ATTRIBUTE, nativeTarget);
              }));
    }

    return configurations;
  }

  private Configuration createDetachedConfiguration(
      Project project,
      Configuration baseConfiguration,
      java.util.function.Consumer<org.gradle.api.attributes.AttributeContainer> attributesSetter) {
    List<Dependency> dependencies = new ArrayList<>(baseConfiguration.getAllDependencies());
    Configuration configuration =
        project.getConfigurations().detachedConfiguration(dependencies.toArray(new Dependency[0]));

    if (!baseConfiguration.getExcludeRules().isEmpty()) {
      for (org.gradle.api.artifacts.ExcludeRule rule : baseConfiguration.getExcludeRules()) {
        configuration.exclude(java.util.Map.of("group", rule.getGroup(), "module", rule.getModule()));
      }
    }

    attributesSetter.accept(configuration.getAttributes());
    return configuration;
  }

  private List<GradleDependency> collectDeclaredDependencies(Configuration cfg) {
    List<GradleDependency> dependencies = new ArrayList<>();
    for (Dependency dependency : cfg.getAllDependencies()) {
      if (dependency instanceof ModuleDependency) {
        ModuleDependency externalDependency = (ModuleDependency) dependency;
        if (externalDependency.getArtifacts().isEmpty()) {
          dependencies.add(
              new GradleDependencyImpl(
                  externalDependency.getGroup(),
                  externalDependency.getName(),
                  externalDependency.getVersion(),
                  null,
                  null,
                  null));
        } else {
          for (DependencyArtifact artifact : externalDependency.getArtifacts()) {
            GradleDependency dep =
                new GradleDependencyImpl(
                    externalDependency.getGroup(),
                    externalDependency.getName(),
                    externalDependency.getVersion(),
                    null,
                    artifact.getClassifier(),
                    artifact.getExtension());
            dependencies.add(dep);
          }
        }
      }
    }
    return dependencies;
  }

  private boolean isBom(ResolvedDependencyResult result) {
    for (Attribute attribute : result.getRequested().getAttributes().keySet()) {
      // Gradle sets this attributes for BOMs
      if (attribute.getName().equals("org.gradle.category")) {
        return result.getRequested().getAttributes().getAttribute(attribute).equals("platform");
      }
    }
    return false;
  }

  private List<GradleResolvedDependency> collectResolvedDependencies(
      Configuration cfg,
      ConcurrentMap<Coordinates, GradleResolvedDependency> coordinatesGradleResolvedDependencyMap) {
    List<GradleResolvedDependency> resolvedRoots = new ArrayList<>();
    ResolutionResult result = cfg.getIncoming().getResolutionResult();
    ResolvedComponentResult root = result.getRoot();

    if (isVerbose()) {
      System.err.println("DEBUG: Resolving configuration: " + cfg.getName());
      System.err.println("Dependency graph: ");
    }

    for (DependencyResult dep : root.getDependencies()) {
      if (dep instanceof ResolvedDependencyResult) {
        ResolvedDependencyResult rdep = (ResolvedDependencyResult) dep;
        if (isVerbose()) {
          System.err.println(
              "  RESOLVED ROOT: "
                  + rdep.getSelected().getId()
                  + " (from "
                  + rdep.getRequested()
                  + ")");
        }
        ResolvedComponentResult selected = rdep.getSelected();
        // we don't want to recurse through a BOM's artifacts
        // as they wil be explicitly specified
        if (isBom(rdep)) {
          continue;
        }

        Set<ComponentIdentifier> visited = new HashSet<>();
        // walk the resolved component graph in depth-first manner
        // and collect all the resolved dependencies
        GradleResolvedDependency info =
            walkResolvedComponent(selected, visited, coordinatesGradleResolvedDependencyMap, 1);
        if (rdep.getRequested() instanceof ModuleComponentSelector) {
          String requested = ((ModuleComponentSelector) rdep.getRequested()).getVersion();
          info.addRequestedVersion(requested);
          info.setConflict(info.getRequestedVersions().size() > 1);
        }

        resolvedRoots.add(info);
      }
    }
    return resolvedRoots;
  }

  private List<GradleUnresolvedDependency> getUnresolvedDependencies(Configuration cfg) {
    List<GradleUnresolvedDependency> unresolvedDependencies = new ArrayList<>();
    ResolutionResult result = cfg.getIncoming().getResolutionResult();
    for (DependencyResult dep : result.getAllDependencies()) {
      if (dep instanceof UnresolvedDependencyResult) {
        UnresolvedDependencyResult rdep = (UnresolvedDependencyResult) dep;
        ModuleComponentSelector selector = (ModuleComponentSelector) rdep.getAttempted();
        Throwable failure = rdep.getFailure();

        if (isVerbose()) {
          System.err.println(
              "UNRESOLVED in "
                  + cfg.getName()
                  + ": "
                  + selector.getGroup()
                  + ":"
                  + selector.getModule()
                  + ":"
                  + selector.getVersion()
                  + " Reason: "
                  + failure);
        }

        GradleUnresolvedDependency.FailureReason reason =
            GradleUnresolvedDependency.FailureReason.INTERNAL;
        // This is an internal API, so we can't check for the type
        // but this maps to artifact not being found and not some other error
        if (failure
            .toString()
            .contains("org.gradle.internal.resolve.ModuleVersionNotFoundException")) {
          reason = GradleUnresolvedDependency.FailureReason.NOT_FOUND;
        }
        GradleUnresolvedDependency unresolved =
            new GradleUnresolvedDependencyImpl(
                selector.getGroup(),
                selector.getModule(),
                selector.getVersion(),
                reason,
                failure.getMessage());
        unresolvedDependencies.add(unresolved);
      }
    }
    return unresolvedDependencies;
  }

  private GradleResolvedDependency walkResolvedComponent(
      ResolvedComponentResult component,
      Set<ComponentIdentifier> visited,
      Map<Coordinates, GradleResolvedDependency> coordinatesGradleResolvedDependencyMap,
      int depth) {
    Coordinates coordinates =
        new Coordinates(
            component.getModuleVersion().getGroup()
                + ":"
                + component.getModuleVersion().getName()
                + ":"
                + component.getModuleVersion().getVersion());

    // Handle cycles as they can exist in resolution
    if (visited.contains(component.getId())) {
      return coordinatesGradleResolvedDependencyMap.get(coordinates);
    }

    visited.add(component.getId());
    if (isVerbose()) {
      System.err.println("  ".repeat(depth) + "→ " + coordinates);
    }

    // We might visit the same node multiple times through the graph, so check if we've visited
    // node before
    GradleResolvedDependency info = coordinatesGradleResolvedDependencyMap.get(coordinates);
    if (info == null) {
      // this is a new artifact yet unvisited
      info = new GradleResolvedDependencyImpl();
      info.setGroup(component.getModuleVersion().getGroup());
      info.setName(component.getModuleVersion().getName());
      info.setVersion(component.getModuleVersion().getVersion());
    }

    info.addRequestedVersion(info.getVersion()); // add a new version that may have been requested

    List<GradleResolvedDependency> children = new ArrayList<>();

    for (DependencyResult dep : component.getDependencies()) {
      if (!(dep instanceof ResolvedDependencyResult)) {
        continue;
      }

      ResolvedDependencyResult resolvedDep = (ResolvedDependencyResult) dep;
      ResolvedComponentResult selected = resolvedDep.getSelected();

      // Skip dependency constraint edges
      // These are not actual dependencies but show up as edges in the graph.
      // If we don't handle this, this can lead to cycles in the graph
      if (resolvedDep.isConstraint()) {
        continue;
      }

      GradleResolvedDependency child =
          walkResolvedComponent(
              selected, visited, coordinatesGradleResolvedDependencyMap, depth + 1);
      if (child == null) {
        continue;
      }
      if (resolvedDep.getRequested() instanceof ModuleComponentSelector) {
        String requestedVersion =
            ((ModuleComponentSelector) resolvedDep.getRequested()).getVersion();
        child.addRequestedVersion(requestedVersion);
        child.setConflict(child.getRequestedVersions().size() > 1);
      }

      children.add(child);
    }

    ComponentSelectionReason reason = component.getSelectionReason();
    List<String> bomDescriptions =
        reason.getDescriptions().stream()
            .map(descriptor -> descriptor.getDescription().toLowerCase())
            .filter(
                description ->
                    description.contains("platform") || description.contains("constraint"))
            .collect(Collectors.toList());
    info.setFromBom(info.isFromBom() || !bomDescriptions.isEmpty());

    LinkedHashMap<String, GradleResolvedDependency> mergedChildren = new LinkedHashMap<>();
    if (info.getChildren() != null) {
      for (GradleResolvedDependency child : info.getChildren()) {
        mergedChildren.put(makeDependencyKey(child), child);
      }
    }
    for (GradleResolvedDependency child : children) {
      mergedChildren.put(makeDependencyKey(child), child);
    }

    info.setChildren(new ArrayList<>(mergedChildren.values()));
    info.setConflict(info.getRequestedVersions().size() > 1);
    coordinatesGradleResolvedDependencyMap.put(coordinates, info);
    return info;
  }

  private String makeDependencyKey(GradleResolvedDependency dependency) {
    return dependency.getGroup() + ":" + dependency.getName() + ":" + dependency.getVersion();
  }

  // The ArtifactView api doesn't provide a way to obtain the classifier (the legacy API does but it
  // doesn't provide a way to obtain additional artifacts like javadoc/sources from what I can tell
  // so we interpolate the classifier based on the artifact file
  private String extractClassifier(File file, ComponentIdentifier id) {
    if (!(id instanceof ModuleComponentIdentifier)) {
      return null;
    }

    ModuleComponentIdentifier module = (ModuleComponentIdentifier) id;
    String version = module.getVersion();
    String artifact = module.getModule();

    String name = file.getName(); // e.g. lib-1.0-sources.jar, lib-1.0.pom

    // Strip extension
    int dotIndex = name.lastIndexOf('.');
    if (dotIndex <= 0) {
      return null;
    }
    String nameWithoutExt = name.substring(0, dotIndex);

    String expectedBase = artifact + "-" + version;

    if (!nameWithoutExt.startsWith(expectedBase)) {
      return null;
    }

    String suffix = nameWithoutExt.substring(expectedBase.length());
    return (suffix.startsWith("-")) ? suffix.substring(1) : null;
  }

  private void collectAllResolvedArtifacts(
      Project project,
      List<Configuration> configurations,
      List<GradleResolvedDependency> resolvedRoots,
      Map<Coordinates, GradleResolvedDependency> coordinatesMap,
      List<GradleDependency> declaredDeps) {

    for (Configuration configuration : configurations) {
      if ("runtimeClasspath".equals(configuration.getName())) {
        ArtifactView apiArtifacts =
            configuration
                .getIncoming()
                .artifactView(
                    spec -> {
                      spec.setLenient(true);
                      spec.attributes(
                          attrs ->
                              attrs.attribute(
                                  Usage.USAGE_ATTRIBUTE,
                                  project.getObjects().named(Usage.class, Usage.JAVA_API)));
                    });
        ArtifactView runtimeArtifacts =
            configuration
                .getIncoming()
                .artifactView(
                    spec -> {
                      spec.setLenient(true);
                      spec.attributes(
                          attrs ->
                              attrs.attribute(
                                  Usage.USAGE_ATTRIBUTE,
                                  project.getObjects().named(Usage.class, Usage.JAVA_RUNTIME)));
                    });
        collectArtifactsFromArtifactView(apiArtifacts, coordinatesMap);
        collectArtifactsFromArtifactView(runtimeArtifacts, coordinatesMap);
      }

      ArtifactView selectedArtifacts =
          configuration
              .getIncoming()
              .artifactView(
                  spec -> {
                    spec.setLenient(true);
                  });
      collectArtifactsFromArtifactView(selectedArtifacts, coordinatesMap);
    }

    // Collect POM files explicitly as gradle doesn't fetch them unless requested
    collectPOMsForAllComponents(project, resolvedRoots, coordinatesMap, declaredDeps);
    // Don't collect conflicting version artifacts - we only need artifacts for the resolved graph
    // The conflicts are tracked for reporting purposes only, we don't need to download rejected
    // versions
  }

  private void collectConflictingVersionArtifacts(
      Project project,
      Map<Coordinates, GradleResolvedDependency> coordinatesGradleResolvedDependencyMap) {
    for (Map.Entry<Coordinates, GradleResolvedDependency> entry :
        coordinatesGradleResolvedDependencyMap.entrySet()) {
      GradleResolvedDependency dependency = entry.getValue();
      // Skip if no conflicts, or if dependency already has artifacts from main resolution
      // (collecting via detached config would bypass resolutionStrategy and override force_version)
      if (dependency.getRequestedVersions().size() <= 1) {
        continue;
      }
      if (!dependency.getArtifacts().isEmpty()) {
        continue; // Already has artifacts, don't re-resolve in detached config
      }
      {
        dependency
            .getRequestedVersions()
            .forEach(
                version -> {
                  Coordinates coordinates =
                      new Coordinates(
                          dependency.getGroup() + ":" + dependency.getName() + ":" + version);

                  Dependency dep = project.getDependencies().create(coordinates + "@jar");

                  Configuration jarCfg = project.getConfigurations().detachedConfiguration(dep);

                  ArtifactView view =
                      jarCfg
                          .getIncoming()
                          .artifactView(
                              spec -> {
                                spec.setLenient(true); // avoid failure if a POM is missing
                              });

                  for (ResolvedArtifactResult artifact : view.getArtifacts().getArtifacts()) {
                    GradleResolvedArtifact resolvedArtifact = new GradleResolvedArtifactImpl();
                    if (artifact.getFile() != null) {
                      resolvedArtifact.setFile(artifact.getFile());
                      GradleResolvedDependency resolvedDependency =
                          coordinatesGradleResolvedDependencyMap.get(entry.getKey());
                      synchronized (resolvedDependency) {
                        resolvedDependency.addArtifact(resolvedArtifact);
                      }
                    }
                  }
                });
      }
    }
  }

  private void collectArtifactsFromArtifactView(
      ArtifactView artifactView,
      Map<Coordinates, GradleResolvedDependency> coordinatesGradleResolvedDependencyMap) {
    Set<ResolvedArtifactResult> resolvedArtifactResults =
        artifactView.getArtifacts().getArtifacts();
    for (ResolvedArtifactResult artifact : resolvedArtifactResults) {
      ComponentIdentifier identifier = artifact.getId().getComponentIdentifier();
      ModuleComponentIdentifier module = (ModuleComponentIdentifier) identifier;
      if (artifact.getFile() != null) {
        GradleResolvedArtifact resolvedArtifact = new GradleResolvedArtifactImpl();
        resolvedArtifact.setFile(artifact.getFile());
        resolvedArtifact.setClassifier(extractClassifier(artifact.getFile(), identifier));
        String fileExtension = Files.getFileExtension(artifact.getFile().getName());
        resolvedArtifact.setExtension(mapPackagingToExtension(fileExtension));
        resolvedArtifact.setVariantAttributes(extractVariantAttributes(artifact));

        Coordinates coordinates =
            new Coordinates(
                module.getGroup() + ":" + module.getModule() + ":" + module.getVersion());
        GradleResolvedDependency resolvedDependency =
            coordinatesGradleResolvedDependencyMap.get(coordinates);
        if (resolvedDependency != null) {
          synchronized (resolvedDependency) {
            maybeAddArtifact(resolvedDependency, resolvedArtifact);
          }
        }
      }
    }
  }

  private Map<String, String> extractVariantAttributes(ResolvedArtifactResult artifact) {
    Map<String, String> variantAttributes = new TreeMap<>();
    artifact
        .getVariant()
        .getAttributes()
        .keySet()
        .forEach(
            attribute -> {
              Object value = artifact.getVariant().getAttributes().getAttribute(attribute);
              if (value != null) {
                variantAttributes.put(attribute.getName(), String.valueOf(value));
              }
            });
    return variantAttributes;
  }

  private void maybeAddArtifact(
      GradleResolvedDependency resolvedDependency, GradleResolvedArtifact candidate) {
    boolean alreadyPresent =
        resolvedDependency.getArtifacts().stream()
            .anyMatch(
                existing ->
                    existing.getFile() != null
                        && existing.getFile().equals(candidate.getFile())
                        && java.util.Objects.equals(existing.getExtension(), candidate.getExtension())
                        && java.util.Objects.equals(
                            existing.getClassifier(), candidate.getClassifier()));
    if (!alreadyPresent) {
      resolvedDependency.addArtifact(candidate);
    }
  }

  private void collectPOMsForAllComponents(
      Project project,
      List<GradleResolvedDependency> resolvedRoots,
      Map<Coordinates, GradleResolvedDependency> coordinatesResolvedDependencyMap,
      List<GradleDependency> declaredDeps) {

    ArtifactResolutionQuery query = project.getDependencies().createArtifactResolutionQuery();
    query.withArtifacts(MavenModule.class, MavenPomArtifact.class);

    boolean hasItems = false;
    for (GradleResolvedDependency dependency : coordinatesResolvedDependencyMap.values()) {
      boolean isDeclaredWithExplicitExtension =
          declaredDeps.stream()
              .anyMatch(
                  declaredDep ->
                      declaredDep.getGroup() != null
                          && declaredDep.getGroup().equals(dependency.getGroup())
                          && declaredDep.getArtifact() != null
                          && declaredDep.getArtifact().equals(dependency.getName())
                          && declaredDep.getVersion() != null
                          && declaredDep.getVersion().equals(dependency.getVersion())
                          && declaredDep.getExtension() != null);

      if (isDeclaredWithExplicitExtension) {
        continue;
      }

      query.forModule(dependency.getGroup(), dependency.getName(), dependency.getVersion());
      hasItems = true;
    }

    if (!hasItems) {
      return;
    }

    ArtifactResolutionResult result = query.execute();

    for (ComponentArtifactsResult component : result.getResolvedComponents()) {
      ComponentIdentifier id = component.getId();
      if (!(id instanceof ModuleComponentIdentifier)) {
        continue;
      }
      ModuleComponentIdentifier module = (ModuleComponentIdentifier) id;
      Coordinates coordinates =
          new Coordinates(module.getGroup() + ":" + module.getModule() + ":" + module.getVersion());

      GradleResolvedDependency resolvedDependency =
          coordinatesResolvedDependencyMap.get(coordinates);
      if (resolvedDependency == null) {
        continue;
      }

      for (ArtifactResult artifact : component.getArtifacts(MavenPomArtifact.class)) {
        if (artifact instanceof ResolvedArtifactResult) {
          ResolvedArtifactResult resolvedArtifactResult = (ResolvedArtifactResult) artifact;
          if (resolvedArtifactResult.getFile() != null) {
            GradleResolvedArtifact resolvedArtifact = new GradleResolvedArtifactImpl();
            resolvedArtifact.setFile(resolvedArtifactResult.getFile());
            String packaging = PomUtil.extractPackagingFromPom(resolvedArtifactResult.getFile());
            resolvedArtifact.setExtension(mapPackagingToExtension(packaging));
            maybeAddArtifact(resolvedDependency, resolvedArtifact);
          }
        }
      }
    }
  }

  private boolean isVerbose() {
    return System.getenv("RJE_VERBOSE") != null;
  }
}
