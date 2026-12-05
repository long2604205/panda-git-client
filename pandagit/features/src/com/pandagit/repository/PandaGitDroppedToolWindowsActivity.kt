// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.actions.ActivateToolWindowAction
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.ActionManagerImpl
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
   *
   * The body catches its own failures. An event that the removal publishes can reach a listener that throws, and an
   * exception that left this method would skip every window after the one that failed, and the retry loop with it.
   */
  private fun drop(project: Project) {
    val application = ApplicationManager.getApplication()
    if (!application.isDispatchThread) {
      runCatching { application.invokeAndWait { dropOnEdt(project) } }
        .onFailure { LOG.warn("PandaGit could not run the tool window cleanup", it) }
      return
    }
    runCatching { dropOnEdt(project) }
      .onFailure { LOG.warn("PandaGit could not run the tool window cleanup", it) }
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
      val actionId = ActivateToolWindowAction.Manager.getActionIdForToolWindow(id)

      // The menu entry goes first, and it is the step that matters: a window that is gone but keeps its action still
      // shows in the More menu, and the menu is what a user sees. The window removal below runs afterwards, and its
      // failure cannot stop this step.
      val action = actionManager.getActionOrStub(actionId)
      // The action can be a stub: only the group holds it, and nothing has asked for it yet. `getAction` answers null
      // for a stub, so the match uses the id, which the group holds either way.
      if (action != null) {
        LOG.info("PandaGit removes the activation action '$actionId'")
        menu?.remove(action, actionId)
      }
      // A tool window that registers itself later, such as the one that a language service creates in its own
      // constructor, adds the action back after the removal. Prohibiting the id stops that for the rest of the session,
      // so the stub in the group stays unresolved and the menu never shows the entry again.
      prohibitActivationAction(actionManager, actionId)

      val toolWindow = manager.getToolWindow(id) ?: continue
      LOG.info("PandaGit removes the tool window '$id'")
      // The removal fires a bus event that a vendor listener can fail on. That failure must not reach the next window
      // of this loop, because one broken listener would then hide every window that follows it.
      runCatching { toolWindow.remove() }
        .onFailure { LOG.warn("PandaGit could not remove the tool window '$id'", it) }
    }
  }

  /**
   * Stops the action from being registered again.
   *
   * The platform offers this as `prohibitAction` on the manager implementation. The call removes the action and marks
   * the id, so a later registration of the same id is refused.
   */
  private fun prohibitActivationAction(actionManager: ActionManager, actionId: String) {
    val implementation = actionManager as? ActionManagerImpl
    if (implementation == null) {
      actionManager.unregisterAction(actionId)
      return
    }
    implementation.prohibitAction(actionId)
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