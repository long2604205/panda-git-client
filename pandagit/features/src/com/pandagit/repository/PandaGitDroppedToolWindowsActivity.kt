// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.actions.ActivateToolWindowAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.util.concurrency.annotations.RequiresEdt
import kotlinx.coroutines.delay

private val LOG = Logger.getInstance(PandaGitDroppedToolWindowsActivity::class.java)

/**
 * Keeps the tool windows that a Git client never runs out of the stripe and out of its menu.
 *
 * A Git client shows a diff, a commit list, and a file tree. It runs no code and browses no symbol, so Find, Run,
 * Debug, Coverage, and Hierarchy only fill the stripe menu and open a panel that cannot work here.
 *
 * The menu reads two sources, and both have to be cleared:
 * - `ToolWindowManager.getToolWindows`, which holds every registered window, so the window is unregistered;
 * - the `ActivateToolWindowActions` group, which names a window by action. The group holds a static
 *   `ActivateFindToolWindow` entry, so Find stays in the menu even after its window is gone. The action is removed from
 *   the group and unregistered, for every dropped window.
 *
 * A caller can register one of these windows again, and `UsageViewContentManagerImpl` registers Find in its own
 * constructor. The listener repeats the removal on every registration event, and a short retry covers a caller that runs
 * between two events.
 */
internal class PandaGitDroppedToolWindowsActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    if (project.isDisposed) {
      return
    }
    // The activity runs on a pooled thread, and both changes below touch the stripe. The first pass hops to the EDT, so
    // the annotation on `drop` holds for every caller.
    drop(project)

    val connection = project.messageBus.connect(project)
    connection.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
      override fun toolWindowsRegistered(ids: List<String>, toolWindowManager: ToolWindowManager) {
        if (ids.none { it in DROPPED_TOOL_WINDOW_SET }) {
          return
        }
        ApplicationManager.getApplication().invokeLater {
          drop(project)
        }
      }

      override fun stateChanged(toolWindowManager: ToolWindowManager,
                                toolWindow: com.intellij.openapi.wm.ToolWindow,
                                changeType: ToolWindowManagerListener.ToolWindowManagerEventType) {
        if (changeType != ToolWindowManagerListener.ToolWindowManagerEventType.ToolWindowAvailable) {
          return
        }
        if (toolWindow.id !in DROPPED_TOOL_WINDOW_SET) {
          return
        }
        ApplicationManager.getApplication().invokeLater {
          drop(project)
        }
      }
    })

    // The tool window initializer runs its pending tasks after the activities, and a service that registers a window
    // on its own creation can run later still. A few bounded retries cover both without keeping a timer alive.
    for (attempt in 1..RECHECK_ATTEMPTS) {
      delay(RECHECK_DELAY_MS)
      if (project.isDisposed) {
        return
      }
      drop(project)
    }
  }

  /**
   * Unregisters every dropped tool window and takes its action out of the stripe menu.
   *
   * The caller can be a pool thread, so the body runs on the EDT and the caller waits for it. Waiting matters for the
   * retry loop: a pass that returned before the window was gone would let the next pass read a stale stripe.
   */
  private fun drop(project: Project) {
    val application = ApplicationManager.getApplication()
    if (!application.isDispatchThread) {
      application.invokeAndWait { dropOnEdt(project) }
      return
    }
    dropOnEdt(project)
  }

  /** The body of [drop], on the EDT. */
  @RequiresEdt
  private fun dropOnEdt(project: Project) {
    if (project.isDisposed) {
      return
    }

    val manager = ToolWindowManager.getInstance(project)
    val actionManager = ActionManager.getInstance()
    val menu = actionManager.getAction(ACTIVATE_ACTIONS_GROUP) as? DefaultActionGroup

    for (id in DROPPED_TOOL_WINDOW_IDS) {
      val toolWindow = manager.getToolWindow(id)
      if (toolWindow != null) {
        LOG.info("PandaGit removes the tool window '$id'")
        toolWindow.remove()
      }

      val actionId = ActivateToolWindowAction.Manager.getActionIdForToolWindow(id)
      val action = actionManager.getAction(actionId)
      if (action != null) {
        LOG.info("PandaGit removes the activation action '$actionId'")
        menu?.remove(action, actionManager)
        actionManager.unregisterAction(actionId)
      }
    }
  }

  private companion object {
    /** The group that the stripe menu reads to name a tool window that has no button. */
    const val ACTIVATE_ACTIONS_GROUP = "ActivateToolWindowActions"

    /** How many times the activity runs the removal again after the first pass. */
    const val RECHECK_ATTEMPTS = 10

    /** The pause between two passes. */
    const val RECHECK_DELAY_MS = 500L
  }
}

/** The tool windows that a PandaGit project never shows. */
internal val DROPPED_TOOL_WINDOW_IDS: List<String> = listOf(
  "Find",
  "Run",
  "Debug",
  "Coverage",
  "Hierarchy",
)

internal val DROPPED_TOOL_WINDOW_SET: Set<String> = DROPPED_TOOL_WINDOW_IDS.toHashSet()