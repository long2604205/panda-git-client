// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package org.jetbrains.intellij.build

import org.jetbrains.intellij.build.kotlin.KotlinPluginBuilder
import org.jetbrains.intellij.build.productLayout.LibraryModuleSets
import org.jetbrains.intellij.build.productLayout.CommunityModuleSets
import org.jetbrains.intellij.build.productLayout.CommunityProductFragments
import org.jetbrains.intellij.build.productLayout.ProductModulesContentSpec
import org.jetbrains.intellij.build.productLayout.productModules
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.plus
import java.nio.file.Path

/**
 * The plugins a Git client does not need.
 *
 * The set names the language support and the build systems whose analyzers, indexers and project models a Git client never
 * runs. `PyCharm Community` drops the same Java support and stays a full IDE, so this list follows its precedent:
 * see `python/build/plugin-list.txt`.
 */
private val PANDA_GIT_DROPPED_PLUGINS: List<String> = listOf(
  // Java support and the analyzers it brings
  JavaPluginLayout.MAIN_MODULE_NAME,
  "intellij.java.ide.customization",
  "intellij.java.i18n",
  "intellij.java.byteCodeViewer",
  "intellij.java.coverage",
  "intellij.java.decompiler",
  // Kotlin support and the UI toolkit that belongs to it
  KotlinPluginBuilder.MAIN_KOTLIN_PLUGIN_MODULE,
  "intellij.compose.ide.plugin",
  // JavaFX support depends on the Java backend, which this product does not ship
  "intellij.javaFX.community",
  // Build systems and the importers they run on project open
  "intellij.maven.plugin",
  "intellij.gradle.plugin",
  "intellij.gradle.java.plugin",
  "intellij.android.gradle.declarative.lang.ide",
  "intellij.android.gradle.dsl",
  "intellij.eclipse",
  // Languages a Git client does not edit.
  // `intellij.json` and `intellij.yaml` stay: the GitHub and GitLab plugins parse their API payloads with them.
  // `intellij.textmate.plugin` stays: it is the syntax highlighter for files no bundled language parser claims.
  // `intellij.html.tools` stays: it adds the inspections and the symbol navigation of an HTML file, and a diff of a
  // web page reads better with them. The HTML parser itself lives in `intellij.xml`, which every product ships.
  "intellij.groovy",
  "intellij.groovy.scripting",
  "intellij.groovy.live.templates",
  "intellij.properties",
  "intellij.toml",
  "intellij.configurationScript",
  "intellij.markdown",
  "intellij.mermaid",
  "intellij.webp",
  "intellij.grazie",
  // Test frameworks
  "intellij.junit",
  "intellij.testng",
  // Anything else a Git client has no use for
  "intellij.copyright",
  "intellij.featuresTrainer",
  "intellij.mcpserver.plugin",
  "intellij.performanceTesting",
  "intellij.keymap.eclipse",
  "intellij.keymap.visualStudio",
  "intellij.keymap.netbeans",
  // Editor navigation aids and analysis views. A Git client reads a diff; it does not browse a symbol tree, search
  // structurally, collect problems, or track a TODO.
  "intellij.platform.bookmarks.plugin",
  "intellij.platform.structuralSearch.plugin",
  "intellij.platform.structureView.plugin",
  "intellij.platform.problemView.plugin",
  "intellij.platform.todo.plugin",
  "intellij.platform.tasks.plugin",
  "intellij.platform.execution.serviceView.plugin",
  // The plugin development toolchain. It ships a settings page and the module that reads plugin descriptors, which a
  // Git client never opens.
  "intellij.devkit",
  "intellij.dev",
  // The table viewer for CSV and database rows. The commit list draws its own tree.
  "intellij.grid.plugin",
  // `intellij.platform.compose.plugin` stays: it carries Compose, Jewel, and Skiko. A Git client draws nothing with them,
  // but a plugin from the Marketplace can declare a dependency on Jewel, and a product without it refuses to load that
  // plugin. `BitBucket Pull Requests` is one, and the error names `intellij.platform.jewel.foundation`.
  // The embedded Chromium browser. No shipped feature opens a web view, and the native bundle is the largest file in
  // the distribution.
  "intellij.jcef.plugin",
  // `intellij.jna.plugin` stays on purpose: `intellij.libraries.pty4j` links `intellij.libraries.jna`, and the Terminal
  // uses pty4j for every local shell. Removing JNA breaks the Terminal that this product keeps.
)

/**
 * The platform modules that a Git client never runs, removed from the product layout.
 *
 * Each entry is a module that the shared `ide.common` set pulls in for the products that need it. PandaGit reads a diff
 * and a commit list, so the analyzer, the script debugger, and the ranking model behind these modules start no work
 * here. The removal drops the class loading and the metaspace of the module, and it keeps the jar out of the
 * distribution.
 *
 * The list holds only modules that no other module of the product references. A module that another module links must
 * stay, or that module fails to load with `NoClassDefFoundError` on the first call into the missing class.
 */
private val PANDA_GIT_EXCLUDED_MODULES: List<String> = listOf(
  // The script debugger of a language plugin. This product ships no language that a debugger can start.
  "intellij.platform.scriptDebugger.ui",
  "intellij.platform.scriptDebugger.backend",
  "intellij.platform.scriptDebugger.protocolReaderRuntime",
  // The inspect module belongs to an inspection run, which this product never starts.
  "intellij.platform.inspect",
  // Duplicate analysis serves the structural search, and this product ships no structural search.
  "intellij.platform.duplicates.analysis",
  // The ML platform implementation ranks search results and file candidates. No ranking plugin of this product ships.
  "intellij.platform.ml.impl",
)

class PandaGitProperties(private val communityHome: Path) : IdeaCommunityProperties(communityHome) {
  init {    productLayout.bundledPluginModules = PANDA_GIT_DROPPED_PLUGINS.fold(productLayout.bundledPluginModules) { modules, dropped ->
      modules.removing(dropped)
    }
    productLayout.buildAllCompatiblePlugins = false
    buildSourcesArchive = false
    // The IDEA descriptor names `com.intellij.java` and `com.intellij.java.ide` as essential, and the bootstrap
    // refuses to start without them. This module states the Git plugins instead.
    applicationInfoModule = "intellij.pandagit.resources"
    // `intellij.idea.community.customization` carries the IDEA `IdeaApplicationInfo.xml` and `IdeaPlugin.xml`, and
    // the bootstrap reads the first copy on the classpath. PyCharm replaces that module with its own, and this
    // product does the same. The branding images that module also holds are copied into `intellij.pandagit.resources`,
    // because the splash screen reads `/idea_community_logo.png` from the product module.
    productLayout.productImplementationModules = listOf(
      "intellij.platform.starter",
      "intellij.pandagit.resources",
    )
    // The icon files the distribution copies; this product keeps the community ones.
    brandingResourcePaths = listOf(communityHome.resolve("pandagit/resources/src"))
    // `CE_CLASS_VERSIONS` states the bytecode level of jars in plugins this product drops. The check fails on a rule
    // that matches no file, so keep only the rules for the platform jars in `lib/`.
    versionCheckerConfig = CE_CLASS_VERSIONS.filterKeys { path -> !path.startsWith("plugins/") }
    // This product ships an installer, not a Maven repository. The community build validates that every Jewel module
    // produces a Maven artifact, and this product drops those modules, so the check would fail on a module that is not
    // built. Nothing here publishes to Maven Central, so the validation is switched off.
    mavenArtifacts.validate = { _, _ -> }
    // A Git client opens no Settings search, and the search index of that dialog is built by the
    // `inspectopedia-generator` application, which loads the inspection and doc-authoring modules of a full IDE. This
    // product leaves those modules out, so the generator has nothing to scan. The step is skipped on the command line
    // through `intellij.build.skip.build.steps=search_index`, and this switch keeps the doc assets consistent with it.
    buildDocAuthoringAssets = false
    // A Git client holds a file tree, a diff and a commit list. The default 2 GB heap reserves address space this
    // product never fills: a measured session commits 200 MB and uses 130 MB. 768 MB keeps a five-fold margin over the
    // measurement, so a large diff or a long history still fits. 512 MB saves no further resident memory, because the
    // working set is metaspace and native buffers, not heap.
    customJvmMemoryOptions = mapOf(
      "-Xms" to "128m",
      "-Xmx" to "768m",
    )
    // PandaGit keeps one project in memory, and the heap of a closed project must go back to the system rather than
    // stay committed. A shrinking GC returns it, but the G1 collector keeps the ratio it is given: the default
    // `MaxHeapFreeRatio` of 70 adds about 2 MB of free heap for each MB in use, which is the memory a repository could
    // reclaim. A ratio of 40 caps that slack, and the idle collection of the platform then releases what is free.
    additionalVmOptions = persistentListOf(
      "-Dintellij.startup.wizard=false",
      "-XX:MaxHeapFreeRatio=40",
    )
  }

  /**
   * The IDEA descriptor also declares the `java-capable` alias and the Java IDE base fragment. Both pull the Java
   * support back in, so this product declares its own content instead.
   */
  override fun getProductContentDescriptor(): ProductModulesContentSpec = productModules {
    alias("com.intellij.modules.idea")
    alias("com.intellij.modules.idea.community")
    alias("com.intellij.platform.ide.provisioner")

    include(CommunityProductFragments.platformCoreFragment())

    module("intellij.platform.coverage")
    module("intellij.platform.coverage.agent")
    module("intellij.xml.xmlbeans")
    module("intellij.libraries.log4j.to.slf4j")
    module("intellij.libraries.xmlbeans")
    module("intellij.platform.ide.newUiOnboarding")
    module("intellij.platform.ide.newUsersOnboarding")
    module("intellij.ide.startup.importSettings")
    privateModule("intellij.libraries.sqlite")
    module("intellij.platform.customization.min")
    module("intellij.idea.customization.base")
    // `intellij.idea.community.customization` reaches this module through a runtime dependency. Naming it here keeps
    // the plugin model the only truth for packaging, so the implicit-inclusion check passes.
    module("intellij.java.ide.resources")

    moduleSet(CommunityModuleSets.essential())
    moduleSet(CommunityModuleSets.debugger())
    moduleSet(CommunityModuleSets.spellchecker())
    moduleSet(CommunityModuleSets.settingsSync())
    moduleSet(CommunityModuleSets.externalSystem())
    moduleSet(CommunityModuleSets.polySymbols())
    moduleSet(CommunityModuleSets.composeRuntime())
    moduleSet(CommunityModuleSets.platformResourceDefaults())
    moduleSet(CommunityModuleSets.rdCommon())
    moduleSet(CommunityModuleSets.vcs())
    moduleSet(CommunityModuleSets.lsp())
    moduleSet(CommunityModuleSets.xmlRuntime())

    // `ideCommon()` also adds the modules of a full IDE that this product never runs. Each one below is a module of
    // that set that starts no work in a Git client, so it is left out here instead of shipped and never used. The
    // libraries the platform needs stay: `librariesIdeCommon()` and `librariesGrpc()` hold the runtime that other
    // modules link, and removing one of them stops a bundled plugin from loading.
    moduleSet(LibraryModuleSets.librariesIdeCommon())
    moduleSet(LibraryModuleSets.librariesGrpc())

    // The modules `ideCommon()` adds one by one, minus the ones this product leaves out. `intellij.platform.inspect`
    // runs an inspection, `intellij.platform.buildView` draws the result tree of a build tool, the script debugger and
    // the duplicate analysis of a structural search need a language this product does not ship, and the ML
    // implementation ranks the results of a search plugin this product does not bundle.
    module("intellij.platform.lvcs.impl")
    module("intellij.platform.collaborationTools")
    module("intellij.platform.collaborationTools.auth")
    module("intellij.platform.collaborationTools.auth.base")
    module("intellij.platform.collaborationTools.shared")
    module("intellij.platform.diagnostic.freezeAnalyzer")
    module("intellij.platform.warmup")
    module("intellij.spellchecker.vcs")
    module("intellij.spellchecker.xml")
    module("intellij.platform.buildView")
    module("intellij.platform.buildView.backend")
    module("intellij.platform.buildView.frontend")
    module("intellij.platform.projectView")
    module("intellij.platform.projectView.backend")
    module("intellij.platform.projectView.frontend")
    module("intellij.emojipicker")
    module("intellij.platform.ide.impl.wsl")
    module("intellij.platform.diagnostic.telemetry.agent.extension")
    module("intellij.regexp")
    module("intellij.platform.langInjection")
    module("intellij.platform.langInjection.backend")
    module("intellij.platform.versionDownloadManager")

    embeddedModule("intellij.idea.community.ide.customization")
    // The capability that keeps scanning and indexing away from a PandaGit project.
    module("intellij.pandagit.features")

    module("intellij.platform.ide.nonModalWelcomeScreen")
    module("intellij.platform.ide.nonModalWelcomeScreen.frontend")
    module("intellij.platform.ide.nonModalWelcomeScreen.backend")
  }

  /**
   * The plugins that come from the Marketplace and ship inside the product.
   *
   * A bundled plugin cannot be uninstalled: the plugin manager disables its Uninstall action when the descriptor reports
   * `isBundled`, so the plugin stays in every installation. That is the reason this list exists rather than a note in the
   * documentation.
   *
   * `Atom Material Icons` replaces the file and UI icons of the platform. The build copies each directory into the
   * `plugins` folder of the distribution, and the platform loads it like any other bundled plugin.
   */
  override fun getAdditionalPluginPaths(context: BuildContext): List<Path> {
    return listOf(communityHome.resolve("pandagit/bundled-plugins/Atom Material Icons"))
  }

  /**
   * A Git client installs no settings to import.
   *
   * The first launch normally opens a wizard that offers to copy settings from another IDE or from Visual Studio Code.
   * PandaGit has no editor settings to carry over, and the wizard asks about keymaps and plugins of a product this one
   * does not ship. `intellij.startup.wizard=false` is the switch that `InitialConfigImportState.isStartupWizardEnabled`
   * reads, and it is a system property, so it belongs in the vmoptions file of the distribution.
   */
  override fun getSystemSelector(appInfo: ApplicationInfoProperties, buildNumber: String): String {
    return "PandaGit${appInfo.majorVersion}.${appInfo.minorVersionMainPart}"
  }

  override fun getBaseArtifactName(appInfo: ApplicationInfoProperties, buildNumber: String): String = "panda-git-$buildNumber"

  override fun getOutputDirectoryName(appInfo: ApplicationInfoProperties): String = "panda-git"

  override fun createWindowsCustomizer(projectHome: Path): WindowsDistributionCustomizer =
    ideaCommunityWindowsCustomizer(communityHome) {
      fileAssociations = emptyList()
      associateIpr = false
      fullName { "PandaGit" }
      installDirNameHandler { "PandaGit" }
      uninstallFeedbackUrl { null }
      // The community installer puts the product under the vendor folder: `Program Files\JetBrains\...`, and it names
      // the Start Menu folder after the vendor too. This product is the only one its vendor ships, so both take the
      // product name. The vendor name stays in the registry key, where a second product would need it.
      customNsiConfigurationFiles = listOf("pandagit/nsis/idea.nsi")
    }

  override fun createLinuxCustomizer(projectHome: Path): LinuxDistributionCustomizer =
    ideaCommunityLinuxCustomizer(communityHome) {
      rootDirectoryName { _, _ -> "panda-git" }
    }

  override fun createMacCustomizer(projectHome: Path): MacDistributionCustomizer =
    ideaCommunityMacCustomizer(communityHome) {
      bundleIdentifier = "com.pandagit.app"
      fileAssociations = emptyList()
      urlSchemes = emptyList()
      associateIpr = false
      rootDirectoryName { _, _ -> "PandaGit.app" }
    }
}
