// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowEx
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

/**
 * The property that records a project whose stripe already holds the Repository tab at the top.
 *
 * The version suffix is raised when the expected place changes. An earlier build moved Repository in front of Project,
 * and a project that ran it holds the flag; the stripe now wants Repository first, above Branch, so the move must run
 * again for that project.
 */
private const val PLACED_KEY: String = "pandagit.repository.placed.v2"

/** The property that records a project whose stripe already lost the Project button. */
private const val PROJECT_BUTTON_HIDDEN_KEY: String = "pandagit.project.button.hidden"

/**
 * The property that records a project whose Project window already moved to the bottom group of the left stripe.
 *
 * It is separate from [PROJECT_BUTTON_HIDDEN_KEY] on purpose. An earlier build hid the button without moving the window,
 * so that flag is already set in a project that has never seen the move. One flag for two steps would skip the second.
 *
 * The version suffix is raised when the move itself changes. A build that wrote the flag without moving the window
 * leaves the flag behind, and the next build must run once more to reach a project that already holds that flag.
 */
private const val PROJECT_BOTTOM_KEY: String = "pandagit.project.moved.bottom.v3"

/**
 * Builds the left and bottom stripes of the factory default layout.
 *
 * The descriptor orders this extension before the platform one, and the layout builder keeps the entry that it already
 * holds. Repository comes first, then Branch, then Project, so the stripe reads Repository, Branch, Project from the top.
 *
 * Branch and Project are side tools, so the platform draws both at the bottom of the stripe, below the plain tools.
 * Version Control stays hidden: its console reports a command, and a user opens it when a command reports something. The
 * tab stays available, so one click brings it back.
 */
internal class PandaGitToolWindowLayout : DefaultToolWindowLayoutExtension {
  override fun buildV1Layout(builder: DefaultToolWindowLayoutBuilder) {
    builder.removeAll { it.id in DROPPED_TOOL_WINDOW_IDS }
    builder.left.addOrUpdate(REPOSITORY_TOOL_WINDOW_ID) {
      weight = 0.25f
      seedIntoExistingLayout()
    }
    // A tool window without an entry in the layout lands under the stripe's More button instead of the stripe itself.
    // Branch is a side tool, so the stripe sorts it after the plain tools and it takes the lower part of the stripe.
    builder.left.addOrUpdate(BRANCH_TOOL_WINDOW_ID) {
      weight = 0.25f
      isSplit = true
      seedIntoExistingLayout()
    }
    // Project joins the same side group, and it is added after Branch, so its button sits below the Branch button. The
    // button stays away until a user opens the window from the stripe's More menu, and a shown window gets its button
    // back at that same place.
    builder.left.addOrUpdate(PROJECT_TOOL_WINDOW_ID) {
      isSplit = true
      hideStripeButton()
    }
    builder.bottom.addOrUpdate(VERSION_CONTROL_TOOL_WINDOW_ID) {
      isVisible = false
    }
  }

  override fun buildV2Layout(builder: DefaultToolWindowLayoutBuilder) {
    buildV1Layout(builder)
  }
}

/**
 * Puts Repository at the top of the left stripe, once for each project.
 *
 * The factory default layout already holds that order, but a project keeps the layout that it saved before this tool
 * window existed: the platform seeds the Repository tab at the end of the stripe. This call moves it once, and the
 * stored flag keeps a later move by the user.
 *
 * The place is the first position of the stripe, not the position above Project. Project now sits in the side group at
 * the bottom of the stripe, together with Branch, so an anchor taken from Project would put Repository below them.
 */
internal fun placeRepositoryAboveProject(project: Project) {
  if (project.isDisposed) {
    return
  }
  val properties = PropertiesComponent.getInstance(project)
  if (properties.getBoolean(PLACED_KEY, false)) {
    return
  }
  if (moveRepositoryToStripeTop(project, ToolWindowManager.getInstance(project))) {
    properties.setValue(PLACED_KEY, true)
  }
}

/**
 * Gives the Project window its place at the bottom of the left stripe, once for each project.
 *
 * Two things happen here, and both keep a later choice by the user:
 * - The stripe button goes away. The window stays available, so the More menu lists it.
 * - The window joins the side group of the stripe, the group that the platform draws at the bottom. A saved layout from
 *   before this change puts it in the top group, above Branch, and that entry survives the factory default.
 *
 * When a user opens the window from the More menu, the platform gives the button back, because a shown window always has
 * one. The side group is what puts that button below Branch.
 */
internal fun placeProjectAtStripeBottom(project: Project) {
  if (project.isDisposed) {
    return
  }
  val properties = PropertiesComponent.getInstance(project)
  val manager = ToolWindowManager.getInstance(project) as? ToolWindowManagerImpl ?: return
  if (!manager.isToolWindowRegistered(PROJECT_TOOL_WINDOW_ID)) {
    return
  }

  if (!properties.getBoolean(PROJECT_BOTTOM_KEY, false)) {
    val layout = manager.getLayout()
    val info = layout.getInfo(PROJECT_TOOL_WINDOW_ID)
    if (info != null) {
      // The side group is what the platform draws at the bottom of the stripe, so the window must join it to sit below
      // Branch. A saved layout from before this change puts it in the top group, where it would sit above Branch.
      info.isSplit = true
      // The button order inside the group follows this number, and Project must come last, below Branch. The number is
      // computed over every entry, Project included, so it is always larger than the current one.
      val anchor = info.anchor
      val maxOrder = layout.getInfos().values.filter { it.anchor == anchor }.maxOfOrNull { it.order } ?: -1
      manager.setToolWindowAnchor(PROJECT_TOOL_WINDOW_ID, anchor, maxOrder + 1)
      // The anchor call can rewrite the side flag of the live window, so the flag is set again through the public API
      // after the layout holds it. Without this step the window stays in the top group for this session.
      (manager.getToolWindow(PROJECT_TOOL_WINDOW_ID) as? ToolWindowEx)?.setSplitMode(true, null)
    }
    properties.setValue(PROJECT_BOTTOM_KEY, true)
  }

  if (!properties.getBoolean(PROJECT_BUTTON_HIDDEN_KEY, false)) {
    manager.setVisibleOnLargeStripe(PROJECT_TOOL_WINDOW_ID, false)
    properties.setValue(PROJECT_BUTTON_HIDDEN_KEY, true)
  }
}

/**
 * Repairs the saved layout of a project when its tool windows register.
 *
 * Two repairs belong here, and both keep what the user chose: Project is moved to the bottom group of the stripe, and the
 * Repository tab is put in front of it once. The show of Version Control waits for the tab to become available, and
 * [PandaGitRepositoryStartupActivity] owns that wait, so a second owner would show a tab that the user closed.
 */
internal class PandaGitRepositoryOrderListener(private val project: Project) : ToolWindowManagerListener {
  override fun toolWindowsRegistered(ids: List<String>, toolWindowManager: ToolWindowManager) {
    // The layout changes on the EDT, and the listener can run on any thread.
    ApplicationManager.getApplication().invokeLater {
      placeProjectAtStripeBottom(project)
      placeRepositoryAboveProject(project)
    }
  }
}

/**
 * Moves Repository to the first position of the left stripe.
 *
 * @return true when the tab already sits first, or when the move succeeded.
 */
private fun moveRepositoryToStripeTop(project: Project, toolWindowManager: ToolWindowManager): Boolean {
  if (project.isDisposed) {
    return false
  }
  val manager = toolWindowManager as? ToolWindowManagerImpl ?: return false
  if (!manager.isToolWindowRegistered(REPOSITORY_TOOL_WINDOW_ID)) {
    return false
  }
  val repository = manager.getToolWindow(REPOSITORY_TOOL_WINDOW_ID) ?: return false
  if (repository.anchor != ToolWindowAnchor.LEFT) {
    return false
  }

  val layout = manager.getLayout()
  val repositoryInfo = layout.getInfo(REPOSITORY_TOOL_WINDOW_ID) ?: return false
  val firstOrder = layout.getInfos().values
    .filter { it.anchor == ToolWindowAnchor.LEFT && it.id != REPOSITORY_TOOL_WINDOW_ID }
    .minOfOrNull { it.order }
  if (firstOrder == null || repositoryInfo.order < firstOrder) {
    return true
  }

  manager.setToolWindowAnchor(REPOSITORY_TOOL_WINDOW_ID, ToolWindowAnchor.LEFT, 0)
  return true
}
