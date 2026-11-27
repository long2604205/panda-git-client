// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.openapi.wm.impl.ToolWindowManagerImpl
import com.intellij.toolWindow.DefaultToolWindowLayoutBuilder
import com.intellij.toolWindow.DefaultToolWindowLayoutExtension

/** The id of the Repository tool window. */
internal const val REPOSITORY_TOOL_WINDOW_ID: String = "Repository"

/** The id of the Project tool window that the Repository tool window sits above. */
internal const val PROJECT_TOOL_WINDOW_ID: String = "Project"

/** The id of the Version Control tool window that PandaGit shows on the bottom stripe. */
internal const val VERSION_CONTROL_TOOL_WINDOW_ID: String = "Version Control"

/** The id of the Branch tool window that PandaGit shows on the lower half of the left stripe. */
internal const val BRANCH_TOOL_WINDOW_ID: String = "Branch"

/** The property that records a project whose stripe already holds the Repository tab above Project. */
private const val PLACED_KEY: String = "pandagit.repository.placed"

/**
 * Adds the Repository tool window to the left stripe of the factory default layout, and shows the Version Control
 * tool window.
 *
 * The descriptor orders this extension before the platform one, and the layout builder keeps the entry that it already
 * holds. Repository therefore sits above Project, and Commit and Structure follow in the platform order.
 *
 * Version Control is a bottom tab, so it fits beside Repository without a split pane. It stays visible, because a Git
 * client reads the change list on the same screen as the recent project list. A layout that a project saved keeps its
 * own visibility, so [ensureVersionControlShown] handles those projects.
 */
internal class PandaGitToolWindowLayout : DefaultToolWindowLayoutExtension {
  override fun buildV1Layout(builder: DefaultToolWindowLayoutBuilder) {
    builder.removeAll { it.id in DROPPED_TOOL_WINDOW_IDS }
    builder.left.addOrUpdate(REPOSITORY_TOOL_WINDOW_ID) {
      weight = 0.25f
      seedIntoExistingLayout()
    }
    // A tool window without an entry in the layout lands under the stripe's More button instead of the stripe itself.
    builder.left.addOrUpdate(BRANCH_TOOL_WINDOW_ID) {
      weight = 0.25f
      isSplit = true
      seedIntoExistingLayout()
    }
    builder.bottom.addOrUpdate(VERSION_CONTROL_TOOL_WINDOW_ID) {
      isVisible = true
    }
  }

  override fun buildV2Layout(builder: DefaultToolWindowLayoutBuilder) {
    buildV1Layout(builder)
  }
}

/**
 * Makes the Repository tab sit above the Project tab, once for each project.
 *
 * The factory default layout already holds that order, but a project keeps the layout that it saved before this tool
 * window existed: the platform seeds the Repository tab at the end of the stripe. This call moves it once, and the
 * stored flag keeps a later move by the user.
 */
internal fun placeRepositoryAboveProject(project: Project) {
  if (project.isDisposed) {
    return
  }
  val properties = PropertiesComponent.getInstance(project)
  if (properties.getBoolean(PLACED_KEY, false)) {
    return
  }
  if (moveAboveProject(project, ToolWindowManager.getInstance(project))) {
    properties.setValue(PLACED_KEY, true)
  }
}

/**
 * Repairs the saved layout and drops the tool windows that PandaGit does not use, when a project registers its tool
 * windows.
 *
 * The tool windows register while a project opens. Only the position of the Repository tab belongs here: the show of
 * Version Control waits for the tab to become available, and [PandaGitRepositoryStartupActivity] owns that wait, so a
 * second owner would show a tab that the user closed.
 */
internal class PandaGitRepositoryOrderListener(private val project: Project) : ToolWindowManagerListener {
  override fun toolWindowsRegistered(ids: List<String>, toolWindowManager: ToolWindowManager) {
    // The layout changes on the EDT, and the listener can run on any thread.
    ApplicationManager.getApplication().invokeLater {
      placeRepositoryAboveProject(project)
    }
  }
}

/**
 * Puts Repository in front of Project.
 *
 * @return true when the tab already sits above Project, or when the move succeeded.
 */
private fun moveAboveProject(project: Project, toolWindowManager: ToolWindowManager): Boolean {
  if (project.isDisposed) {
    return false
  }
  val manager = toolWindowManager as? ToolWindowManagerImpl ?: return false
  if (!manager.isToolWindowRegistered(REPOSITORY_TOOL_WINDOW_ID) ||
      !manager.isToolWindowRegistered(PROJECT_TOOL_WINDOW_ID)) {
    return false
  }
  val repository = manager.getToolWindow(REPOSITORY_TOOL_WINDOW_ID) ?: return false
  val projectWindow = manager.getToolWindow(PROJECT_TOOL_WINDOW_ID) ?: return false
  if (repository.anchor != ToolWindowAnchor.LEFT || projectWindow.anchor != ToolWindowAnchor.LEFT) {
    return false
  }

  val layout = manager.getLayout()
  val projectInfo = layout.getInfo(PROJECT_TOOL_WINDOW_ID) ?: return false
  val repositoryInfo = layout.getInfo(REPOSITORY_TOOL_WINDOW_ID) ?: return false
  if (projectInfo.order < 0) {
    // The stripe has no order yet, so there is nothing to place the tab in front of.
    return false
  }
  if (repositoryInfo.order in 0 until projectInfo.order) {
    return true
  }

  manager.setToolWindowAnchor(REPOSITORY_TOOL_WINDOW_ID, ToolWindowAnchor.LEFT, projectInfo.order)
  return true
}
