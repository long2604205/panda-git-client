// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.util.messages.MessageBusConnection
import com.pandagit.branch.PandaGitConsoleOnlyActivity
import com.pandagit.branch.PandaGitLogEditorTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opens a project on the Repository tab, with the Version Control tab below it.
 *
 * The platform presents the Project view while the project frame is allocated, and a post-startup activity runs after
 * that. Activating the Repository tab here therefore wins over the Project view, which the same stripe hides.
 *
 * Version Control starts unavailable on purpose. `VcsToolWindowFactory.shouldBeAvailable` answers false, because a
 * version control root is not known while the frame is built. The tab becomes available later, when the version control
 * manager reports a mapping, and that moment raises `ToolWindowAvailable`. The activity shows the tab now if it is
 * already available, and the listener shows it when it becomes available. The listener stops at the first success, so a
 * tab that the user closes afterwards stays closed.
 */
internal class PandaGitRepositoryStartupActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    withContext(Dispatchers.EDT) {
      if (project.isDisposed) {
        return@withContext
      }
      placeRepositoryAboveProject(project)

      val repository = ToolWindowManager.getInstance(project).getToolWindow(REPOSITORY_TOOL_WINDOW_ID)
      if (repository != null && repository.isAvailable && !repository.isActive) {
        repository.activate(null)
      }
    }

    // The log of a PandaGit project lives in an editor tab, because there is no log tool window to hold it.
    PandaGitLogEditorTab.install(project)
    // The Version Control tool window keeps its console and drops the Log tab, which repeats the same history.
    PandaGitConsoleOnlyActivity.install(project)

    val connection = project.messageBus.connect(project)
    withContext(Dispatchers.EDT) {
      if (showVersionControlOnce(project, connection)) {
        return@withContext
      }
    }
    connection.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
      override fun stateChanged(toolWindowManager: ToolWindowManager,
                                toolWindow: ToolWindow,
                                changeType: ToolWindowManagerListener.ToolWindowManagerEventType) {
        if (changeType != ToolWindowManagerListener.ToolWindowManagerEventType.ToolWindowAvailable) {
          return
        }
        if (toolWindow.id != VERSION_CONTROL_TOOL_WINDOW_ID) {
          return
        }
        // The event can arrive on any thread, and showing a tool window needs the EDT.
        ApplicationManager.getApplication().invokeLater {
          showVersionControlOnce(project, connection)
        }
      }
    })
  }

  /**
   * Shows the Version Control tab when it is available and hidden.
   *
   * Belongs on the EDT, because showing a tool window changes the layout.
   *
   * @return true when the work is done, either because the tab is visible or because it was shown now.
   */
  private fun showVersionControlOnce(project: Project, connection: MessageBusConnection): Boolean {
    if (project.isDisposed) {
      connection.disconnect()
      return true
    }
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(VERSION_CONTROL_TOOL_WINDOW_ID) ?: return false
    if (toolWindow.isVisible) {
      // The project restored the tab, which is a choice of the user.
      connection.disconnect()
      return true
    }
    if (!toolWindow.isAvailable) {
      return false
    }
    toolWindow.show()
    connection.disconnect()
    return true
  }
}
