// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.MainMenuDisplayMode
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.openapi.wm.impl.content.BaseLabel
import com.intellij.openapi.wm.impl.content.ToolWindowContentUi
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.intellij.ui.content.impl.ContentManagerImpl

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
 * result of a command. The console is also not closeable and carries no window title of its own: that pair makes the
 * platform draw the title of the window alone, with no second tab pill beside it.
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
   * The listener lives as long as the project, because the window can rebuild its tabs at any time.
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
          trimLater(project, contentManager)
        }

        override fun contentRemoved(event: ContentManagerEvent) {
          trimLater(project, contentManager)
        }
      }
      contentManager.addContentManagerListener(listener)
      trimNow(project, contentManager)
    }
  }

  /**
   * Runs the trim after the current batch of changes ends.
   *
   * The platform can add several contents in one go. Removing one in the middle of that batch confuses the manager, so
   * the trim waits for the batch to finish.
   */
  private fun trimLater(project: Project, contentManager: ContentManager) {
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
      trimNow(project, contentManager)
    }
  }

  /**
   * Removes the Log tab, and hides the pill of the console tab.
   *
   * A window that shows no console yet is left alone: its contents are still being built, and the listener reports the
   * moment they arrive.
   */
  private fun trimNow(project: Project, contentManager: ContentManager) {
    if (contentManager.isDisposed) {
      return
    }
    val contents = contentManager.contents
    val console = contents.firstOrNull { it.tabName == CONSOLE_TAB_NAME }
    // The removal happens in reverse, so an index that shifts cannot skip a tab.
    for (content in contents.reversed()) {
      if (content.tabName == LOG_TAB_NAME) {
        contentManager.removeContent(content, true)
      }
    }
    if (console != null) {
      hideTabPill(console)
      hideTabToolbars(project, contentManager)
    }
  }

  /**
   * Hides the pill of the one tab, and keeps the title of the window.
   *
   * The header draws a title from the window, and a pill for each content. With one content the two read the same word,
   * so the pill is a second copy of the title. The platform drops the pill of a single content under two conditions, and
   * both are needed here:
   * - the window title of the content is blank, so the pill has no text to draw;
   * - the pill carries no active icon, because one active icon switches the drawing to the icon-only pill.
   *
   * The one icon of a tab is the close button, and it is active while the content is closeable. The console is part of
   * the frame, so it is not closeable, and that call also removes the icon.
   *
   * The title label of the window is untouched, so the header reads "Console" once. The gear and the hide button sit in
   * the other half of the header, and they stay.
   */
  private fun hideTabPill(console: Content) {
    if (console.isCloseable) {
      console.isCloseable = false
    }
    if (!console.toolwindowTitle.isNullOrEmpty()) {
      console.toolwindowTitle = ""
    }
  }

  /**
   * Hides the toolbar of tab actions, which holds the add button and the drop-down arrow.
   *
   * The tab actions belong to the strip, not to the tab, so dropping the pill leaves them in place. The window shows one
   * content and accepts no other, so an add button has nothing to add, and an arrow that lists tabs has one entry.
   *
   * The strip puts the toolbar in the same panel as the tabs. Each child that is not a tab label is a toolbar, and it
   * goes. The title label and any remaining tab label are kept. The action list of the window is cleared as well, so a
   * rebuild of the header has nothing to put back.
   */
  private fun hideTabToolbars(project: Project, contentManager: ContentManager) {
    val contentUi = (contentManager as? ContentManagerImpl)?.ui as? ToolWindowContentUi ?: return
    val tabStrip = contentUi.getTabComponent()
    var changed = false
    for (child in tabStrip.components) {
      if (child is BaseLabel) {
        continue
      }
      if (child.isVisible) {
        child.isVisible = false
        changed = true
      }
    }
    if (changed) {
      tabStrip.revalidate()
      tabStrip.repaint()
    }

    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.VCS) ?: return
    (toolWindow as? ToolWindowEx)?.setTabActions()
  }

  /** The content manager of the Version Control tool window, or `null` while the window does not exist yet. */
  private fun contentManagerOf(project: Project): ContentManager? {
    return ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.VCS)?.contentManager
  }
}
