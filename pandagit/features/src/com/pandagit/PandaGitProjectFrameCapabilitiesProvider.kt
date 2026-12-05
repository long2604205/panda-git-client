// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ex.ProjectFrameCapabilitiesProvider
import com.intellij.openapi.wm.ex.ProjectFrameCapability
import com.intellij.openapi.wm.ex.ProjectFrameUiPolicy

/**
 * Keeps scanning and indexing away from every project PandaGit opens, and opens the Repository tab.
 *
 * A Git client reads the repository, the working tree and the commit graph. It never resolves a source symbol, so no
 * code that runs on a PandaGit project reads an index. The capability makes the platform skip the scan that would
 * build one: `UnindexedFilesScannerExecutorImpl` returns before it walks a file, and `FileBasedIndex` answers an empty
 * result instead of waiting for one.
 *
 * The repository itself stays reachable. `ProjectRootEntity` still registers the project directory as
 * `CONTENT_NON_INDEXABLE`, so the Project View lists the tree, the editor opens a file, and a version control mapping
 * still points at a real directory.
 *
 * The UI policy names the Repository tab as the tab to activate on start. The platform activates it before it presents
 * the Project view, so a project opens on the recent project list and not on the file tree. The Project tab stays hidden
 * at start, because a Git client begins on a repository, and the file tree joins on a click. The same policy applies to
 * every way a project can open, so File > Open lands on the Repository tab like every other path.
 */
internal class PandaGitProjectFrameCapabilitiesProvider : ProjectFrameCapabilitiesProvider {
  override fun getCapabilities(project: Project): Set<ProjectFrameCapability> {
    return setOf(ProjectFrameCapability.SUPPRESS_INDEXING_ACTIVITIES)
  }

  override fun getUiPolicy(project: Project, capabilities: Set<ProjectFrameCapability>): ProjectFrameUiPolicy? {
    if (!capabilities.contains(ProjectFrameCapability.SUPPRESS_INDEXING_ACTIVITIES)) {
      return null
    }
    return ProjectFrameUiPolicy(
      startupToolWindowIdToActivate = REPOSITORY_TOOL_WINDOW_ID,
      // The Project view has no stripe button: it stays reachable under the stripe's More menu, and a user who wants
      // the file tree opens it from there. The window itself is untouched, so that click shows the usual tree.
      toolWindowIdsToHideOnStartup = setOf(PROJECT_TOOL_WINDOW_ID),
    )
  }

  private companion object {
    const val REPOSITORY_TOOL_WINDOW_ID = "Repository"
    const val PROJECT_TOOL_WINDOW_ID = "Project"
  }
}
