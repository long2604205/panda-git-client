// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.MainMenuDisplayMode
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener

/** The tab id that the version control log uses in the Version Control tool window. */
private const val LOG_TAB_NAME: String = "Log"

/** The tab id that the console uses in the Version Control tool window. */
private const val CONSOLE_TAB_NAME: String = "Console"

/** How long to wait before another attempt to find the Version Control tool window. */
private const val RETRY_DELAY_MILLIS: Int = 300

/** How many times to wait for the Version Control tool window. */
private const val RETRY_ATTEMPTS: Int = 100

/**
 * Leaves the Version Control tool window with its console and nothing else.
 *
 * The window opens with a Log tab, which reads the commit history. PandaGit shows that history in its Git Logs editor tab,
 * so the Log tab only repeats what the editor area already holds. The console stays, because a Git client prints the
 * result of a command, and it is pinned so a stray click does not hide the one tab that remains.
 *
 * The platform rebuilds the contents of the window whenever the version control configuration changes, for example when
 * a user opens another project. That rebuild adds the Log tab again, and it can add it after this class has already
 * looked. A listener is therefore the only reliable place to act: every added tab is checked as it arrives, and the Log
 * tab is removed on the spot.
 */
internal object PandaGitConsoleOnlyActivity {
  /**
   * Watches the Version Control tool window and trims it whenever its contents change.
   *
   * The listener lives as long as the project, because the window can rebuild its tabs at any time. The console is pinned
   * once, the first time it appears.
   */
  fun install(project: Project) {
    install(project, attemptsLeft = RETRY_ATTEMPTS)
    renameToConsole(project)
  }

  /**
   * Renames the window and gives it the console icon.
   *
   * The window holds one tab after the trim, and that tab is the console. A tab named after version control, with the
   * version control icon, would describe a place where a user reads a change list, and this window no longer holds one.
   */
  private fun renameToConsole(project: Project) {
    runInEdt {
      if (project.isDisposed) {
        return@runInEdt
      }
      val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.VCS) ?: return@runInEdt
      toolWindow.setStripeTitle(CONSOLE_TAB_NAME)
      toolWindow.setTitle(CONSOLE_TAB_NAME)
      // The terminal already owns the shell icon, and a second tab with the same icon reads as a second terminal.
      // The log icon names what this window really holds: the history of Git commands.
      toolWindow.setIcon(AllIcons.Vcs.History)
    }
  }

  /**
   * Watches the window, and waits for it when it does not exist yet.
   *
   * A project opens before the Version Control tool window is built, so the first attempt can find no window. The
   * attempt repeats until the window appears, then the listener takes over and the retries stop.
   */
  private fun install(project: Project, attemptsLeft: Int) {
    if (attemptsLeft <= 0 || project.isDisposed) {
      return
    }
    runInEdt {
      if (project.isDisposed) {
        return@runInEdt
      }
      val contentManager = contentManagerOf(project)
      if (contentManager == null) {
        com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
          install(project, attemptsLeft - 1)
        }, RETRY_DELAY_MILLIS)
        return@runInEdt
      }
      val listener = object : ContentManagerListener {
        override fun contentAdded(event: ContentManagerEvent) {
          trimLater(contentManager)
        }

        override fun contentRemoved(event: ContentManagerEvent) {
          trimLater(contentManager)
        }
      }
      contentManager.addContentManagerListener(listener)
      trimNow(contentManager)
    }
  }

  /**
   * Runs the trim after the current batch of changes ends.
   *
   * The platform can add several contents in one go. Removing one in the middle of that batch confuses the manager, so
   * the trim waits for the batch to finish.
   */
  private fun trimLater(contentManager: ContentManager) {
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
      trimNow(contentManager)
    }
  }

  /**
   * Removes the Log tab and pins the console.
   *
   * A window that shows no console yet is left alone: its contents are still being built, and the listener reports the
   * moment they arrive.
   */
  private fun trimNow(contentManager: ContentManager) {
    if (contentManager.isDisposed) {
      return
    }
    val contents = contentManager.contents
    val console = contents.firstOrNull { it.tabName == CONSOLE_TAB_NAME }
    if (console != null) {
      pinConsole(console)
    }
    // The removal happens in reverse, so an index that shifts cannot skip a tab.
    for (content in contents.reversed()) {
      if (content.tabName == LOG_TAB_NAME) {
        contentManager.removeContent(content, true)
      }
    }
  }

  /** Pins the console, so the one tab that remains cannot be closed by a stray click. */
  private fun pinConsole(console: Content) {
    if (!console.isPinnable) {
      console.isPinnable = true
    }
    if (!console.isPinned) {
      console.isPinned = true
    }
  }

  /** The content manager of the Version Control tool window, or `null` while the window does not exist yet. */
  private fun contentManagerOf(project: Project): ContentManager? {
    return ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.VCS)?.contentManager
  }
}
