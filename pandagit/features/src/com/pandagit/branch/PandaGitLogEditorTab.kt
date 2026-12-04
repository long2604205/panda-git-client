// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.ui.Splitter
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.LastComputedIconCache
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsListener
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFilePreCloseCheck
import com.intellij.ui.tabs.JBTabs
import com.intellij.ui.tabs.impl.JBTabsImpl
import com.intellij.ide.ui.customization.CustomActionsSchema
import com.intellij.util.Alarm
import com.intellij.util.messages.MessageBusConnection
import com.intellij.vcs.log.impl.VcsProjectLog
import com.intellij.vcs.log.impl.VcsLogProjectTabsProperties
import com.intellij.vcs.log.impl.VcsLogTabLocation
import com.intellij.vcs.log.ui.VcsLogUiEx
import com.intellij.vcs.log.ui.editor.VcsLogFile
import git4idea.ui.branch.dashboard.SHOW_GIT_BRANCHES_LOG_PROPERTY

/** Marks the editor tab that holds the Git log of a PandaGit project. */
internal val PINNED_LOG_TAB: Key<Boolean> = Key.create("pandagit.log.tab.pinned")

/** Marks a log file whose icon cache was already dropped, so the work happens once. */
private val LOG_ICON_APPLIED: Key<Boolean> = Key.create("pandagit.log.tab.icon.applied")

/**
 * Puts the Git log of the project into an editor tab, and keeps it there.
 *
 * A PandaGit project shows no log tool window, so the log belongs in the editor area. The tab is pinned, and a close
 * request is refused: the log is part of the project frame, not one of the files a user opens and closes.
 *
 * The tab opens through the action that the platform already provides for this exact job. That action owns the parts of
 * the log that are not public, so this class never reaches into the log itself.
 */
internal object PandaGitLogEditorTab {
  private val LOG: Logger = Logger.getInstance(PandaGitLogEditorTab::class.java)

  /** The id of the platform action that opens the log in an editor tab. */
  private const val OPEN_LOG_IN_EDITOR_ACTION_ID: String = "Vcs.Log.OpenAnotherTabInEditor"

  /** The name that the Git plugin gives to the splitter that holds the branch tree. */
  private const val BRANCH_SPLITTER_NAME: String = "Log Branches Panel Splitter"

  /** How long to wait before another attempt to remove the branch panel. */
  private const val RETRY_DELAY_MILLIS: Int = 300

  /**
   * How many times the tab waits for the VCS roots of a project.
   *
   * The roots are resolved asynchronously, and a repository opened for the first time reports none for a while. The
   * bound covers that wait, and a project with no repository reaches it and stops.
   */
  private const val OPEN_ATTEMPTS: Int = 100

  /** How long to wait between two attempts to reach the VCS roots. */
  private const val OPEN_RETRY_MILLIS: Int = 300

  /**
   * How many times the tab waits for the platform to restore a log tab it recorded.
   *
   * The restore happens while the project opens, so a record that produces no tab after a few seconds is stale, and the
   * tab is opened from scratch instead. A longer wait would leave the editor area empty when the restore failed.
   */
  private const val RESTORE_WAIT_ATTEMPTS: Int = 10

  /**
   * Watches the editor area, and opens the log tab whenever the project holds a Git repository.
   *
   * Nothing is remembered about an earlier tab. The platform can dispose the log and build a new one at any time, for
   * example when a version control root is added, and the new tab must open just like the first one.
   */
  fun install(project: Project) {
    val connection = project.messageBus.connect(project)
    connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
      override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
        if (file is VcsLogFile) {
          decorate(project, file)
          closeDuplicateLogTabs(project, file)
        }
      }
    })

    // A project that restores its editor tabs opens them before a post-startup activity runs, so the event above never
    // fires for them. The tabs that already exist need the same treatment.
    // The check runs twice: once now for a restored tab, and once after the log is ready for a new one.
    ApplicationManager.getApplication().invokeLater {
      if (project.isDisposed) {
        return@invokeLater
      }
      for (file in FileEditorManager.getInstance(project).openFiles) {
        if (file is VcsLogFile) {
          decorate(project, file)
        }
      }
      hideBranchPanelEventually(project)
    }

    // A project opens before its version control roots are known, so the first attempt can find no repository. The
    // configuration event reports the moment the roots arrive.
    connection.subscribe(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED, VcsListener { ensureLogTab(project, connection) })
    ensureLogTab(project, connection)
  }

  /**
   * Marks the log tab as fixed, and drops its close button and its context menu.
   *
   * A restored tab and a new tab need exactly the same treatment, so one method serves both.
   */
  private fun decorate(project: Project, file: VirtualFile) {
    file.putUserData(PINNED_LOG_TAB, true)
    file.putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
    file.putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    stripTabDecorations(project, file)
  }

  /**
   * Removes the close button and the context menu from the log tab.
   *
   * The tab carries no close action of its own, so the cross and the pin both go away. The tab strip answers a right
   * click with an empty group for this one tab, so the menu shows nothing for the log while every other tab keeps its
   * own menu.
   */
  private fun stripTabDecorations(project: Project, file: VirtualFile) {
    val manager = FileEditorManagerEx.getInstanceEx(project)

    // The platform caches the icon of a file, so the first computed icon would follow the tab across a restart. The
    // cache entry for this file goes away, and the tab then takes the icon below.
    if (file.getUserData(LOG_ICON_APPLIED) != true) {
      file.putUserData(LOG_ICON_APPLIED, true)
      LastComputedIconCache.clear(file)
      manager.updateFilePresentation(file)
    }

    for (window in manager.windows) {
      val tab = window.findCompositeAndTab(file)?.second ?: continue
      tab.setTabLabelActions(DefaultActionGroup(), ActionPlaces.EDITOR_TAB)
      tab.setTabPaneActions(null)
      // The icon is set on the tab itself. A file icon provider answers the platform once, when the tab is built, and a
      // restored tab keeps whatever icon it was built with.
      tab.setIcon(LOG_TAB_ICON)
      installedStrips.add(window.tabbedPane.tabs)
    }
    guardStripMenus(project)
  }

  /** The tab strips that already answer a right click with nothing for the log tab. */
  private val installedStrips = java.util.Collections.newSetFromMap(java.util.WeakHashMap<JBTabs, Boolean>())

  /**
   * Replaces the popup group of every editor tab strip with one that keeps the log tab silent.
   *
   * A strip holds one popup group for every tab, so the group itself must decide. It asks the strip which tab the click
   * came from, and answers nothing for the log tab and the usual menu for the rest.
   */
  private fun guardStripMenus(project: Project) {
    if (project.isDisposed) {
      return
    }
    val manager = FileEditorManagerEx.getInstanceEx(project)
    for (window in manager.windows) {
      val tabs = window.tabbedPane.tabs as? JBTabsImpl ?: continue
      if (!installedStrips.add(tabs)) {
        continue
      }
      tabs.setPopupGroup(java.util.function.Supplier {
        object : DefaultActionGroup() {
          override fun getChildren(e: AnActionEvent?): Array<AnAction> {
            val info = tabs.popupInfo
            if (info != null && info.`object` is VcsLogFile) {
              return AnAction.EMPTY_ARRAY
            }
            val original = originalGroup() ?: return AnAction.EMPTY_ARRAY
            return original.getChildren(e)
          }
        }
      }, ActionPlaces.EDITOR_TAB_POPUP, false)
    }
  }

  /** The group that the platform would show without this guard. */
  private fun originalGroup(): ActionGroup? {
    return CustomActionsSchema.getInstance()
      .getCorrectedAction(IdeActions.GROUP_EDITOR_TAB_POPUP) as? ActionGroup
  }

  /**
   * Opens the log in an editor tab, unless the project shows one already, one was saved, or one is being opened now.
   *
   * Two sources can produce the tab. The platform restores the log tabs that the project saved, and this class opens the
   * tab for a project that saved none. The saved list answers before the restore runs, so a project with a saved tab
   * never opens a second one.
   *
   * The tab shows the log only. PandaGit already shows the branch list in its own Branch tool window, so the branch
   * panel of the log is switched off: one branch list serves the whole frame.
   *
   * A project without a Git repository has no log to open, so the call does nothing there. The VCS roots of a project
   * are resolved asynchronously, and a project opened for the first time reaches this call before they exist, so a
   * bounded retry waits for the log to become available. Without the retry the first open of a repository showed no log
   * and every later open showed one, because the roots were then cached on disk.
   */
  /**
   * Ensures the project shows a log tab in the editor area.
   *
   * The platform owns the position of a log tab. When the log opens in an editor tab, the platform writes
   * `VcsLogTabLocation.EDITOR` into [VcsLogProjectTabsProperties], and `VcsLogTabsManager.createTabs` reads that record
   * on the next start and restores the tab itself. This class therefore never keeps a position of its own: the record is
   * the state, and the action that the platform provides is the only way to create it.
   *
   * The record and the frame can disagree for a moment. A project restores its editor tabs asynchronously, and a file
   * that the project opens on its own, such as a README, can be restored first. While the restore is still running the
   * frame holds no log tab yet, and opening one now would either duplicate it or fail. The call therefore waits for the
   * restore while a record exists, and opens the tab only when the record is absent, or when the restore finished
   * without producing the tab.
   */
  private fun ensureLogTab(
    project: Project,
    connection: MessageBusConnection,
    attemptsLeft: Int = OPEN_ATTEMPTS,
    restoreWaitLeft: Int = RESTORE_WAIT_ATTEMPTS,
  ) {
    runInEdt {
      if (project.isDisposed) {
        connection.disconnect()
        return@runInEdt
      }
      if (hasTab(project)) {
        hideBranchPanelEventually(project)
        return@runInEdt
      }
      if (!VcsProjectLog.isAvailable(project)) {
        if (attemptsLeft <= 1) {
          LOG.info("PandaGit opens no log tab: the project reports no Git repository")
          return@runInEdt
        }
        retryOpen(project, connection, attemptsLeft, restoreWaitLeft)
        return@runInEdt
      }
      // A record of an editor tab is a promise that the platform restores the tab. The restore runs after the other
      // restored tabs, so the frame can be empty for a moment. The wait is short: the restore happens while the project
      // opens, and a record that produces no tab after that is stale.
      if (hasEditorTabRecord(project) && restoreWaitLeft > 0) {
        LOG.info("PandaGit waits for the restored log tab, $restoreWaitLeft attempts left")
        Alarm(Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
          ensureLogTab(project, connection, attemptsLeft, restoreWaitLeft - 1)
        }, OPEN_RETRY_MILLIS)
        return@runInEdt
      }
      val actionManager = ActionManager.getInstance()
      val action = actionManager.getAction(OPEN_LOG_IN_EDITOR_ACTION_ID) ?: return@runInEdt
      // The action reads the project from the data context, so the context carries it.
      val dataContext = SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project)
      action.actionPerformed(AnActionEvent.createFromAnAction(action, null, ActionPlaces.UNKNOWN, dataContext))
      if (hasTab(project)) {
        hideBranchPanelEventually(project)
      }
      else if (attemptsLeft > 1) {
        // The action can answer without a tab while the log data is still loading.
        retryOpen(project, connection, attemptsLeft, restoreWaitLeft)
      }
    }
  }

  /** Asks again after a short pause, so a restore or a load has time to finish. */
  private fun retryOpen(
    project: Project,
    connection: MessageBusConnection,
    attemptsLeft: Int,
    restoreWaitLeft: Int,
  ) {
    Alarm(Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
      ensureLogTab(project, connection, attemptsLeft - 1, restoreWaitLeft)
    }, OPEN_RETRY_MILLIS)
  }

  /**
   * Whether the platform recorded a log tab for the editor area.
   *
   * The record is written by the platform when a log tab opens, and read by the platform on the next start, so it
   * answers "will a tab appear" before the restore has produced it.
   */
  private fun hasEditorTabRecord(project: Project): Boolean {
    return project.service<VcsLogProjectTabsProperties>().tabs.values.any { it === VcsLogTabLocation.EDITOR }
  }

  /**
   * Repeats the branch removal until the log UI exists, then stops.
   *
   * The log UI is built on demand, after the tab appears, and building it can take a moment. A retry loop without a
   * delay would finish before the first UI exists, so the delay is real. The retry stops as soon as a log UI is found,
   * or after a short bound, so a project that never builds a log leaves no work behind.
   */
  private fun hideBranchPanelEventually(project: Project, attemptsLeft: Int = 100) {
    if (attemptsLeft <= 0 || project.isDisposed) {
      return
    }
    Alarm(Alarm.ThreadToUse.SWING_THREAD, project).addRequest(Runnable {
      if (project.isDisposed) {
        return@Runnable
      }
      val uis = VcsProjectLog.getInstance(project).logManager?.getLogUis()?.filterIsInstance<VcsLogUiEx>().orEmpty()
      if (uis.isEmpty()) {
        hideBranchPanelEventually(project, attemptsLeft - 1)
        return@Runnable
      }
      for (ui in uis) {
        val properties = ui.properties
        if (properties.exists(SHOW_GIT_BRANCHES_LOG_PROPERTY) && properties[SHOW_GIT_BRANCHES_LOG_PROPERTY]) {
          properties[SHOW_GIT_BRANCHES_LOG_PROPERTY] = false
        }
        ui.mainComponent?.let(::detachBranchPanel)
      }
    }, RETRY_DELAY_MILLIS)
  }

  /**
   * Removes the branch panel of a log, and leaves the commit table in its place.
   *
   * The Git log lays itself out as a wrapper with two parts: a narrow stripe on the left, and a splitter that holds the
   * branch tree beside the commit table. Turning the branch property off hides the tree, but the stripe and the
   * splitter still hold their share of the width, so a gap remains. This method takes the commit table out of the
   * splitter and puts it in place of the whole wrapper.
   *
   * The parts are nested in wrapper panels, so the walk is recursive.
   */
  private fun detachBranchPanel(component: java.awt.Component) {
    if (component is Splitter && component.name == BRANCH_SPLITTER_NAME) {
      val table = component.secondComponent
      val wrapper = component.parent as? java.awt.Container
      if (table == null || wrapper == null) {
        return
      }
      // The wrapper holds the stripe on the left and the splitter in the centre. Laying the table across the whole
      // wrapper drops both at once.
      wrapper.removeAll()
      wrapper.layout = java.awt.BorderLayout()
      wrapper.add(table, java.awt.BorderLayout.CENTER)
      wrapper.revalidate()
      wrapper.repaint()
      return
    }
    if (component is java.awt.Container) {
      for (child in component.components.toList()) {
        detachBranchPanel(child)
      }
    }
  }

  /**
   * Whether the project shows a log tab in its editor area.
   *
   * This reads the frame, not the saved list, because the saved list can name a tab that the platform failed to restore.
   * The frame is the only place that answers what the user sees.
   */
  private fun hasTab(project: Project): Boolean {
    return FileEditorManager.getInstance(project).openFiles.any { it is VcsLogFile }
  }

  /**
   * Closes every log tab of the project except [keep].
   *
   * PandaGit shows one log for the project. A tab that is already open when another one appears is a leftover from an
   * earlier attempt, and it would only show the same commits twice.
   */
  private fun closeDuplicateLogTabs(project: Project, keep: VirtualFile) {
    val manager = FileEditorManager.getInstance(project)
    for (file in manager.openFiles) {
      if (file is VcsLogFile && file !== keep) {
        file.putUserData(PINNED_LOG_TAB, false)
        manager.closeFile(file)
      }
    }
  }
}

/**
 * Refuses the close of the pinned log tab, and only of that tab.
 *
 * The editor area asks every registered check before it closes a file. A check that refuses one file leaves the other
 * tabs alone, so a source file still closes with its usual prompt.
 */
internal class PandaGitLogTabCloseGuard : VirtualFilePreCloseCheck {
  override fun canCloseFile(file: VirtualFile): Boolean = file.getUserData(PINNED_LOG_TAB) != true

  override fun filterFilesToClose(files: Collection<VirtualFile>): Collection<VirtualFile> {
    return files.filter { it.getUserData(PINNED_LOG_TAB) != true }
  }
}
