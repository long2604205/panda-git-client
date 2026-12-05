// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.openapi.wm.impl.ToolWindowManagerImpl
import com.intellij.toolWindow.DefaultToolWindowLayoutBuilder
import com.intellij.toolWindow.DefaultToolWindowLayoutExtension
import com.intellij.util.Alarm

/** The id of the Repository tool window. */
internal const val REPOSITORY_TOOL_WINDOW_ID: String = "Repository"

/** The id of the Project tool window that the Repository tool window sits above. */
internal const val PROJECT_TOOL_WINDOW_ID: String = "Project"

/** The id of the Version Control tool window that PandaGit shows on the bottom stripe. */
internal const val VERSION_CONTROL_TOOL_WINDOW_ID: String = "Version Control"

/** The id of the Branch tool window that PandaGit shows on the lower half of the left stripe. */
internal const val BRANCH_TOOL_WINDOW_ID: String = "Branch"

/** The property that records a project whose stripe already holds the Repository tab at the top. */
private const val PLACED_KEY: String = "pandagit.repository.placed.v2"

/** The property that records a project whose stripe already lost the Project button. */
private const val PROJECT_BUTTON_HIDDEN_KEY: String = "pandagit.project.button.hidden"

/** How many times the Project repair runs while the frame setup finishes. */
private const val LAYOUT_REPAIR_ATTEMPTS: Int = 12

/** The pause between two passes of the repair. A restore needs real time, so the pause is not zero. */
private const val LAYOUT_REPAIR_DELAY_MILLIS: Int = 400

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
 * Puts the Project window below Branch in the side group of the left stripe.
 *
 * The function reads the live state on every start instead of trusting a stored flag. A flag was the source of a long
 * series of failures: a build wrote it before the move reached the layout, and every later build then skipped the move
 * for a project that never had it. A check of the current state cannot go stale that way.
 *
 * The repair is idempotent. When Project already sits in the side group with an order after Branch, the function returns
 * without touching anything, so a move that the user made later is not undone. Otherwise it writes the entry and applies
 * it to the live window.
 *
 * The button stays hidden from the stripe. The window itself stays available, so the More menu lists it.
 */
internal fun placeProjectAtStripeBottom(project: Project) {
  if (project.isDisposed) {
    return
  }
  val properties = PropertiesComponent.getInstance(project)
  val manager = ToolWindowManager.getInstance(project) as? ToolWindowManagerImpl ?: return

  if (!properties.getBoolean(PROJECT_BUTTON_HIDDEN_KEY, false)) {
    manager.setVisibleOnLargeStripe(PROJECT_TOOL_WINDOW_ID, false)
    properties.setValue(PROJECT_BUTTON_HIDDEN_KEY, true)
  }

  if (!manager.isToolWindowRegistered(PROJECT_TOOL_WINDOW_ID)) {
    return
  }
  val toolWindow = manager.getToolWindow(PROJECT_TOOL_WINDOW_ID) ?: return
  val layout = manager.getLayout()
  val info = layout.getInfo(PROJECT_TOOL_WINDOW_ID) ?: return
  val branch = layout.getInfo(BRANCH_TOOL_WINDOW_ID)

  // The side flag is what the stripe sorts on: a side tool always comes after a plain tool, no matter the order number.
  // Both the layout entry and the live window must carry it, because the stripe reads the live window.
  val hasSideFlag = info.isSplit && toolWindow.isSplitMode()
  // Inside the side group the order number decides. Project must sit after Branch. When Branch is absent, any order is
  // accepted, because there is nothing to sit under.
  val isAfterBranch = branch == null || info.order > branch.order

  if (hasSideFlag && isAfterBranch) {
    return
  }

  val anchor = info.anchor
  val order = if (branch != null && branch.anchor == anchor) branch.order + 1 else info.order
  // The layout entry is written before the anchor call. That call applies the entry to the live window, and it copies
  // the entry as it stands, so a flag written after the call would not reach the window.
  info.isSplit = true
  manager.setToolWindowAnchor(PROJECT_TOOL_WINDOW_ID, anchor, order)
  // The live window follows the entry. `setSplitMode` skips its own layout write when the window already reports the
  // flag, and that skip is harmless here, because the entry already holds it.
  if (!toolWindow.isSplitMode()) {
    toolWindow.setSplitMode(true, null)
  }
}

/**
 * Repairs the saved layout of a project when its tool windows register.
 *
 * The platform restores the saved layout after the tool windows register, and that restore can write the old Project
 * entry back. One pass that runs before the restore would be undone without any sign, so the repair runs again a few
 * times. Every pass is idempotent: a layout that already holds the place is left alone.
 */
internal class PandaGitRepositoryOrderListener(private val project: Project) : ToolWindowManagerListener {
  override fun toolWindowsRegistered(ids: List<String>, toolWindowManager: ToolWindowManager) {
    // The layout changes on the EDT, and the listener can run on any thread.
    ApplicationManager.getApplication().invokeLater {
      placeRepositoryAboveProject(project)
      placeProjectAtStripeBottom(project, attemptsLeft = LAYOUT_REPAIR_ATTEMPTS)
    }
  }
}

/**
 * Runs the Project repair again after the platform restore.
 *
 * The pause is real, because the restore happens later in the frame setup, not in the same task. The bound is a safety
 * stop; the pass ends early when the layout already holds the place.
 */
private fun placeProjectAtStripeBottom(project: Project, attemptsLeft: Int) {
  placeProjectAtStripeBottom(project)
  if (attemptsLeft <= 1 || project.isDisposed) {
    return
  }
  Alarm(Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
    placeProjectAtStripeBottom(project, attemptsLeft - 1)
  }, LAYOUT_REPAIR_DELAY_MILLIS)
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
