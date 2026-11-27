// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsListener
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.IdeBorderFactory.createBorder
import com.intellij.ui.SideBorder
import com.intellij.ui.content.ContentFactory
import com.intellij.util.Alarm
import com.intellij.vcs.log.data.VcsLogData
import com.intellij.vcs.log.impl.VcsLogManager
import com.intellij.vcs.log.impl.VcsProjectLog
import git4idea.GitDisposable
import git4idea.repo.GitRepositoryManager
import git4idea.ui.branch.dashboard.AsyncBranchesDashboardTreeModel
import git4idea.ui.branch.dashboard.BranchesDashboardTreeComponent
import git4idea.ui.branch.dashboard.BranchesDashboardTreeModelBase
import git4idea.ui.branch.dashboard.SyncBranchesDashboardTreeModel
import kotlinx.coroutines.cancel
import java.awt.BorderLayout
import javax.swing.Icon
import javax.swing.JPanel

/**
 * The Branch tool window of PandaGit: the branch panel of the Git tool window, without the log.
 *
 * The panel is the Git component itself. [BranchesDashboardTreeComponent] draws the same tree, with the same icons, the
 * same colours, the same search field, the same toolbar and the same context menu. The toolbar stands on the left of
 * the tree, the search field sits above it, and the search field carries the same rounded outline. The panel adds no
 * widget of its own, so a change in the Git plugin reaches this one.
 *
 * The tree needs the branch model of the Git plugin, and that model needs the log data of the project. A project holds
 * one log data, so this panel reads the shared one. A second log data would wait forever on the storage lock of the
 * first.
 *
 * The panel builds itself when the tab first opens. A project that never opens the tab pays nothing.
 */
internal class PandaGitBranchPanel(
  private val project: Project,
) : JPanel(BorderLayout()), Disposable {
  /** Holds the widgets of the current log data, and goes away with them when the panel is rebuilt. */
  private var contentDisposable: Disposable? = null

  private var disposed = false

  init {
    isOpaque = false
    // A repository change replaces the log of the project, and the branch model of the old log reads the old roots. The
    // panel is rebuilt so it reads the log that matches the repositories that exist now.
    project.messageBus.connect(this).subscribe(ProjectLevelVcsManager.VCS_CONFIGURATION_CHANGED, VcsListener { rebuild(invalidate = true) })
    project.messageBus.connect(this).subscribe(VcsProjectLog.VCS_PROJECT_LOG_CHANGED, object : VcsProjectLog.ProjectLogListener {
      override fun logCreated(manager: VcsLogManager) = rebuild(invalidate = true)

      override fun logDisposed(manager: VcsLogManager) = clear()
    })
    rebuild()
  }

  override fun dispose() {
    disposed = true
    clear()
  }

  /** Drops the widgets of the current log data. Runs on the event dispatch thread. */
  private fun clear() {
    val current = contentDisposable ?: return
    contentDisposable = null
    removeAll()
    Disposer.dispose(current)
    revalidate()
    repaint()
  }

  /**
   * Builds the panel from the shared log data of the project.
   *
   * A project without a Git repository has no branch to draw, and no log data to ask for, so the panel stays empty
   * until a repository arrives. [VcsProjectLog.runWhenLogIsReady] creates the log data on demand and calls back on the
   * event dispatch thread.
   *
   * A new version control root gives the project a new log data, and the old panel reads the old one. [invalidate] drops
   * that panel, so the next build reads the log data that holds the new root. A root that arrives for another reason
   * keeps the panel: the branch model already listens to the repositories, and it redraws its own tree.
   *
   * The version control configuration event can arrive on any thread, so every change lands on the event dispatch
   * thread before it touches a widget.
   */
  private fun rebuild(invalidate: Boolean = false, attemptsLeft: Int = 100) {
    runInEdt {
      if (disposed) {
        return@runInEdt
      }
      if (invalidate) {
        clear()
      }
      if (contentDisposable != null) {
        return@runInEdt
      }
      val repositories = runCatching { GitRepositoryManager.getInstance(project).repositories }.getOrDefault(emptyList())
      if (repositories.isEmpty()) {
        clear()
        // A repository can arrive a moment after the project opens, so the panel waits instead of giving up.
        retryLater(attemptsLeft)
        return@runInEdt
      }
      val manager = VcsProjectLog.getInstance(project).logManager
      if (manager == null) {
        // The log is built on demand, and the build takes a moment. The panel waits for it rather than staying empty.
        VcsProjectLog.runWhenLogIsReady(project) { ready ->
          runInEdt {
            build(ready.dataManager)
          }
        }
        retryLater(attemptsLeft)
        return@runInEdt
      }
      build(manager.dataManager)
    }
  }

  /**
   * Schedules another attempt after a short delay.
   *
   * A new project reaches the branch panel before its log exists. A single attempt would leave the panel empty for the
   * rest of the session, so the attempt repeats, and stops on its own when the panel is built or the bound is reached.
   */
  private fun retryLater(attemptsLeft: Int) {
    if (attemptsLeft <= 0 || disposed) {
      return
    }
    // One alarm serves every attempt, so a retry chain registers one listener on the panel rather than one per attempt.
    val alarm = retryAlarm ?: Alarm(Alarm.ThreadToUse.SWING_THREAD, this).also { retryAlarm = it }
    alarm.addRequest(Runnable {
      if (!disposed && contentDisposable == null) {
        rebuild(invalidate = false, attemptsLeft = attemptsLeft - 1)
      }
    }, RETRY_DELAY_MILLIS)
  }

  /** The alarm that drives the retry chain, or `null` before the first attempt. */
  private var retryAlarm: Alarm? = null

  private fun build(logData: VcsLogData) {
    if (disposed || contentDisposable != null) {
      return
    }
    val disposable = Disposer.newDisposable("PandaGit branch panel")

    // A failure here must leave the panel empty rather than half-built, so the flag flips only after every widget
    // exists.
    val toolbar = createToolbar()
    val model = createModel(disposable, logData)
    // The same arguments as the Git tool window: the search field goes above the tree, and the panel frames the tree.
    // The handler carries a selection to the log, so the two panels stay in step.
    val treePanel = BranchesDashboardTreeComponent.create(
      disposable,
      project,
      model,
      PandaGitBranchSelectionHandler(project),
      BranchesDashboardTreeComponent.SearchLook.Inline(),
    ).apply {
      border = createBorder(SideBorder.LEFT)
    }
    toolbar.targetComponent = treePanel

    contentDisposable = disposable
    add(toolbar.component, BorderLayout.WEST)
    add(treePanel, BorderLayout.CENTER)
    revalidate()
    repaint()
  }

  /**
   * Builds the model that the Git branch panel uses.
   *
   * The Git plugin picks the asynchronous model by the same registry key, so this panel follows the same choice.
   */
  private fun createModel(disposable: Disposable, logData: VcsLogData): BranchesDashboardTreeModelBase {
    val model: BranchesDashboardTreeModelBase = if (Registry.`is`("git.log.branches.use.async.tree.model", true)) {
      val scope = GitDisposable.getInstance(project).childScope("PandaGit branches tree")
        .also { created -> Disposer.register(disposable) { created.cancel() } }
      AsyncBranchesDashboardTreeModel(scope, logData)
    }
    else {
      SyncBranchesDashboardTreeModel(logData)
    }
    Disposer.register(disposable, model)
    return model
  }

  /**
   * Builds the toolbar of the Git branch panel, minus the button that goes to the log.
   *
   * PandaGit holds no log view of its own, so a button that jumps to one from this toolbar would do nothing. The other
   * buttons are the ones the Git panel offers: new branch, update, delete, diff, my branches, fetch, favourite, the
   * branch settings, expand and collapse.
   */
  private fun createToolbar(): ActionToolbar {
    val group = BranchesDashboardTreeComponent.createActionGroup()
    val actionManager = ActionManager.getInstance()
    actionManager.getAction(LOG_NAVIGATION_ACTION_ID)?.let { group.remove(it) }

    return actionManager.createActionToolbar("PandaGit.Branch", group, false)
  }

  private companion object {
    /** The id of the action that scrolls the Git log to the selected branch. */
    const val LOG_NAVIGATION_ACTION_ID: String = "Git.Log.Branches.Navigate.Log.To.Selected.Branch"

    /** How long to wait before another attempt to build the panel. */
    const val RETRY_DELAY_MILLIS: Int = 300
  }
}

/**
 * Registers the Branch tool window.
 *
 * The window holds the branch panel of the Git tool window. It stays available for every project, because the version
 * control roots arrive after the tool windows register: a window that starts unavailable would never appear, and the
 * event that would turn it on has already fired by then.
 */
internal class PandaGitBranchToolWindowFactory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val panel = PandaGitBranchPanel(project)
    val content = ContentFactory.getInstance().createContent(panel, "", false)
    content.isCloseable = false
    content.setDisposer(panel)
    toolWindow.contentManager.addContent(content)
  }

  override suspend fun isApplicableAsync(project: Project): Boolean = !project.isDefault && !project.isWelcomeProject()

  override val icon: Icon
    get() = AllIcons.Vcs.Branch

  override fun init(toolWindow: ToolWindow) {
    toolWindow.setStripeTitleProvider { PandaGitBranchBundle.message("branch.stripe.title") }
  }
}
