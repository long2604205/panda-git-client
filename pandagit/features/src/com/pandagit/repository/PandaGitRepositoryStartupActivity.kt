// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.GeneralSettings
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.EmptyAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.util.Alarm
import com.intellij.vcs.console.VcsConsoleTabService
import com.pandagit.PandaGitSingleProject
import com.pandagit.branch.PandaGitConsoleOnlyActivity
import com.pandagit.branch.PandaGitLogEditorTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Opens a project on the Repository tab, with the Branch tab below it.
 *
 * The platform presents the Project view while the project frame is allocated, and a post-startup activity runs after
 * that. Activating the Repository tab here therefore wins over the Project view, which the same stripe hides.
 *
 * The Branch tab is activated on the lower half of the left stripe, because a Git client starts on the branches. The
 * Version Control tool window is hidden instead: its console is a tool for a command that failed, not the place a user
 * begins.
 */
internal class PandaGitRepositoryStartupActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    // A Git client reads one repository. The projects that are open beside this one are closed here, so the process
    // keeps the memory of the repository in front alone. A platform open usually closes the previous project itself; this
    // call covers the paths that leave a second window behind.
    PandaGitSingleProject.closeOtherProjects(project)

    withContext(Dispatchers.EDT) {
      if (project.isDisposed) {
        return@withContext
      }
      placeRepositoryAboveProject(project)
      placeProjectAtStripeBottom(project)

      val repository = ToolWindowManager.getInstance(project).getToolWindow(REPOSITORY_TOOL_WINDOW_ID)
      if (repository != null && repository.isAvailable && !repository.isActive) {
        repository.activate(null)
      }
      activateBranch(project)
    }

    // The log of a PandaGit project lives in an editor tab, because there is no log tool window to hold it.
    PandaGitLogEditorTab.install(project)
    // The Version Control tool window keeps its console and drops the Log tab, which repeats the same history.
    PandaGitConsoleOnlyActivity.install(project)
    // The console tab exists from the first frame, so the window is never empty. The window stays hidden: a user opens
    // it when a command has something to report, and the tab is then already in place.
    VcsConsoleTabService.getInstance(project).ensureConsoleTabExists()

    hideVersionControlOnStartup(project)
    activateRepositoryOnce(project)
  }

  /**
   * Puts the Repository tab in front once, at startup.
   *
   * A project opened through File > Open can land on the Project view while the platform builds the tree. One correction
   * at startup is enough. Reacting to every show of the Project tab would fight the user: a click on that tab would move
   * the selection straight back to Repository, and the Project view could never open.
   */
  private fun activateRepositoryOnce(project: Project) {
    val connection = project.messageBus.connect(project)
    connection.subscribe(ToolWindowManagerListener.TOPIC, object : ToolWindowManagerListener {
      override fun stateChanged(toolWindowManager: ToolWindowManager) {
        if (project.isDisposed) {
          connection.disconnect()
          return
        }
        val repository = toolWindowManager.getToolWindow(REPOSITORY_TOOL_WINDOW_ID)
        if (repository == null || !repository.isAvailable) {
          return
        }
        if (!repository.isActive) {
          repository.activate(null)
        }
        // One correction, then the listener leaves the choice of tab to the user.
        connection.disconnect()
      }
    })
  }

  /**
   * Activates the Branch tab on the lower half of the left stripe.
   *
   * The tab can register after this activity runs, so the call waits for the tab to exist and to be available.
   */
  private fun activateBranch(project: Project, attemptsLeft: Int = 100) {
    if (attemptsLeft <= 0 || project.isDisposed) {
      return
    }
    val branch = ToolWindowManager.getInstance(project).getToolWindow(BRANCH_TOOL_WINDOW_ID)
    if (branch == null || !branch.isAvailable) {
      Alarm(Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
        activateBranch(project, attemptsLeft - 1)
      }, RETRY_DELAY_MILLIS)
      return
    }
    if (!branch.isActive) {
      branch.activate(null)
    }
  }

  /**
   * Hides the Version Control tool window, unless the user left it open.
   *
   * A project keeps the visibility that it saved, so a tab that the user opened stays open. The first run of a project
   * has no saved state, and there the tab starts hidden.
   */
  private fun hideVersionControlOnStartup(project: Project) {
    val properties = PropertiesComponent.getInstance(project)
    if (properties.getBoolean(VERSION_CONTROL_HIDDEN_KEY, false)) {
      return
    }
    properties.setValue(VERSION_CONTROL_HIDDEN_KEY, true)
    Alarm(Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
      if (project.isDisposed) {
        return@Runnable
      }
      val versionControl = ToolWindowManager.getInstance(project).getToolWindow(VERSION_CONTROL_TOOL_WINDOW_ID)
      if (versionControl != null && versionControl.isVisible) {
        versionControl.hide()
      }
    }, RETRY_DELAY_MILLIS)
  }

  private companion object {
    /** Records that this project already started with the Version Control tab hidden. */
    const val VERSION_CONTROL_HIDDEN_KEY: String = "pandagit.versionControl.hidden"

    /** How long to wait before another attempt to reach a tool window. */
    const val RETRY_DELAY_MILLIS: Int = 300
  }
}
