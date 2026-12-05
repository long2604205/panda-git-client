// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.ui.customization.CustomActionsSchema
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.LastComputedIconCache
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsListener
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFilePreCloseCheck
import com.intellij.ui.tabs.impl.JBTabsImpl
import com.intellij.util.Alarm
import com.intellij.util.messages.MessageBusConnection
import com.intellij.vcs.log.impl.VcsProjectLog
import com.intellij.vcs.log.impl.VcsLogProjectTabsProperties
import com.intellij.vcs.log.impl.VcsLogTabLocation
import com.intellij.vcs.log.ui.editor.VcsLogFile
import java.util.concurrent.atomic.AtomicBoolean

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
 *
 * The editor area of a PandaGit project holds the log tab alone. A user reads a source file to understand a change, and
 * the branch tree and the log already show the same repository. Those files belong to the work of the moment, so they
 * stay while the project is open: a click on the log tab, or a click back on a file, changes nothing.
 *
 * A repository switch, or a close and a new open, is the one moment to clear. The files of that moment are closed and
 * dropped from the editor history, so the saved workspace holds the log tab alone and the next open of the repository
 * restores the log. The clear runs when the project closes, and again when the next open finds a restored file. It
 * never runs on a tab activation, a focus change, or a click on the log tab.
 */
internal object PandaGitLogEditorTab {
  private val LOG: Logger = Logger.getInstance(PandaGitLogEditorTab::class.java)

  /** Whether the application exit hook is already installed, so it is installed once and not once per project. */
  private val EXIT_HOOK_INSTALLED = AtomicBoolean(false)

  /** The id of the platform action that opens the log in an editor tab. */
  private const val OPEN_LOG_IN_EDITOR_ACTION_ID: String = "Vcs.Log.OpenAnotherTabInEditor"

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
   *
   * The files of an earlier session are cleared once, when the project opens. A click on the log tab, or a click on a
   * source file, does not clear anything: a user moves between the log and the files of one repository all the time, and
   * those files belong to that work.
   */
  fun install(project: Project) {
    // The platform usually restores the saved editor tabs before a post-startup activity runs, but the order is not
    // guaranteed. The set below starts with the files in the frame now, and it also takes a file that appears before the
    // log tab. A file that a user opens after the log tab is in place is not in the set, so no click on the log tab takes
    // it away.
    val earlierSession = java.util.Collections.synchronizedSet(
      FileEditorManager.getInstance(project).openFiles.filterTo(HashSet()) { it !is VcsLogFile },
    )
    val cleared = AtomicBoolean(false)

    /** Closes the files of the earlier session one time, when the log tab holds the editor area. */
    fun closeEarlierSessionOnce() {
      if (!cleared.compareAndSet(false, true)) {
        return
      }
      clearFiles(project, synchronized(earlierSession) { earlierSession.toList() })
    }

    val connection = project.messageBus.connect(project)
    connection.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
      override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
        if (file is VcsLogFile) {
          decorate(project, file)
          closeDuplicateLogTabs(project, file)
          // The log is in place, so the frame is complete, and the files of the earlier session go. The clear waits for
          // the next event loop turn, where the tab strip has the new tab.
          ApplicationManager.getApplication().invokeLater { closeEarlierSessionOnce() }
        }
        else if (!cleared.get()) {
          // The log tab has not appeared yet, so this file is part of the restore, not a file of this session.
          earlierSession.add(file)
        }
      }
    })

    // A project that restores a log tab opens it before a post-startup activity runs, so the event above never fires for
    // it. The tab needs the same treatment, and it marks the moment to clear the earlier files.
    ApplicationManager.getApplication().invokeLater {
      if (project.isDisposed) {
        return@invokeLater
      }
      for (file in FileEditorManager.getInstance(project).openFiles) {
        if (file is VcsLogFile) {
          decorate(project, file)
          closeDuplicateLogTabs(project, file)
        }
      }
      if (hasTab(project)) {
        closeEarlierSessionOnce()
      }
    }

    // A project opens before its version control roots are known, so the first attempt can find no repository. The
    // configuration event reports the moment the roots arrive.
    connection.subscribe(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED, VcsListener {
      ensureLogTab(project, connection)
    })
    ensureLogTab(project, connection)

    // A project that closes writes its open editors to the workspace file, and the next open restores them. The hook
    // below runs before that write, so the saved list holds the log tab alone. The application bus is used because the
    // project-level connections are already disconnected when the hook runs. The project is the disposable, so the
    // subscription goes away with the project.
    //
    // An exit of the application saves every project before it announces the close, so the project hook below runs too
    // late for that save. The exit hook of this class runs before it instead.
    ApplicationManager.getApplication().messageBus.connect(project).subscribe(
      ProjectCloseListener.TOPIC,
      object : ProjectCloseListener {
        override fun projectClosingBeforeSave(closingProject: Project) {
          // The topic is application level, so every project receives the close of every other project. The editor area
          // of this project is cleared only for this project.
          if (closingProject !== project) {
            return
          }
          clearEditorAreaOnClose(project)
        }
      },
    )
    installExitHookOnce()
  }

  /**
   * Clears the editor area of a project that is about to close.
   *
   * The platform saves the open editors of a project when it closes, and restores them the next time. A source file of
   * this session would come back with them, although the frame of a PandaGit project holds the log alone. The files are
   * therefore closed and dropped from the editor history before the save runs.
   *
   * A close of a file belongs to the event dispatch thread, and the save follows at once, so the work runs here only on
   * that thread. A close of a project runs on the dispatch thread, and this branch covers it. When the hook arrives from
   * another thread, the clear of the next open closes the restored files instead, because a later task would miss the
   * save.
   *
   * A failure here is logged and never stops the close.
   */
  private fun clearEditorAreaOnClose(project: Project) {
    if (!ApplicationManager.getApplication().isDispatchThread) {
      LOG.info("PandaGit leaves the editor cleanup to the next open: the close did not run on the dispatch thread")
      return
    }
    runCatching { clearAllFiles(project) }
      .onFailure { LOG.warn("PandaGit did not clear the editor area of the closing project", it) }
  }

  /**
   * Clears the editor area of every open project before the application saves them on exit.
   *
   * The exit of the application saves the projects in one step, before any project announces its close. A file of this
   * session would therefore be saved with the workspace, and the next open would restore it. This hook runs before the
   * save, on the dispatch thread, and clears every open project.
   *
   * An exit can close several projects, and each one installs this class, so the hook is registered once for the
   * application and never once per project.
   */
  private fun installExitHookOnce() {
    if (!EXIT_HOOK_INSTALLED.compareAndSet(false, true)) {
      return
    }
    ApplicationManager.getApplication().messageBus.connect().subscribe(
      AppLifecycleListener.TOPIC,
      object : AppLifecycleListener {
        override fun beforeAppWillBeClosed(isRestart: Boolean) {
          for (openProject in ProjectManager.getInstance().openProjects) {
            if (openProject.isDisposed) {
              continue
            }
            runCatching { clearAllFiles(openProject) }
              .onFailure { LOG.warn("PandaGit did not clear the editor area of a project on exit", it) }
          }
        }
      },
    )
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
    }
    guardStripMenus(project)
  }

  /**
   * Replaces the popup group of every editor tab strip with one that keeps the log tab silent.
   *
   * A strip holds one popup group for every tab, so the group itself must decide. It asks the strip which tab the click
   * came from, and answers nothing for the log tab and the usual menu for the rest.
   *
   * A strip can be built again for another editor window, and the platform writes its own group at that moment. The call
   * therefore runs on every window that exists, and installs its group again. The group is a supplier that reads the
   * strip at click time, so the same group answers for every tab of the strip.
   */
  private fun guardStripMenus(project: Project) {
    if (project.isDisposed) {
      return
    }
    val manager = FileEditorManagerEx.getInstanceEx(project)
    for (window in manager.windows) {
      val tabs = window.tabbedPane.tabs as? JBTabsImpl ?: continue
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
   * Closes the editor files named by [files], and drops each one from the editor history.
   *
   * The frame of a PandaGit project shows one repository, and the log is its editor area. A source file of an earlier
   * session is a look at that repository, not a document of the frame. `closeFile` removes the file from the open set,
   * and the history entry goes with it, so the platform saves the log alone and the next open restores nothing else.
   *
   * A file with unsaved changes is left open. Closing it would throw the changes away without a question. The platform
   * saves such a file with the workspace, and the clear of the next session finds it unmodified and closes it there.
   */
  private fun clearFiles(project: Project, files: Collection<VirtualFile>) {
    if (project.isDisposed) {
      return
    }
    val manager = FileEditorManager.getInstance(project)
    val documents = FileDocumentManager.getInstance()
    val history = runCatching { EditorHistoryManager.getInstance(project) }.getOrNull()
    for (file in files) {
      if (file is VcsLogFile || !file.isValid || !manager.isFileOpen(file)) {
        continue
      }
      if (documents.isFileModified(file)) {
        continue
      }
      manager.closeFile(file)
      history?.removeFile(file)
    }
  }

  /**
   * Clears every editor file of the project except the log tab.
   *
   * This runs at close, where no file of the frame belongs to the work of the next session. The log tab is the one tab
   * that stays, so the platform saves it and restores it on the next open.
   */
  private fun clearAllFiles(project: Project) {
    if (project.isDisposed) {
      return
    }
    val manager = FileEditorManager.getInstance(project)
    clearFiles(project, manager.openFiles.filter { it !is VcsLogFile })
  }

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
      if (!hasTab(project) && attemptsLeft > 1) {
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
