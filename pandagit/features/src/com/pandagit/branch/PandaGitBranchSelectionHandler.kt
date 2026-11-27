// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Comparing
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.log.VcsLogBranchLikeFilter
import com.intellij.vcs.log.VcsLogFilterCollection
import com.intellij.vcs.log.VcsLogRootFilter
import com.intellij.vcs.log.data.roots
import com.intellij.vcs.log.impl.VcsProjectLog
import com.intellij.vcs.log.ui.MainVcsLogUi
import com.intellij.vcs.log.ui.filter.VcsLogFilterUiEx
import com.intellij.vcs.log.visible.filters.VcsLogFilterObject
import com.intellij.vcs.log.visible.filters.with
import com.intellij.vcs.log.visible.filters.without
import git4idea.repo.GitRepository
import git4idea.ui.branch.dashboard.BranchesDashboardFilteringLogic
import git4idea.ui.branch.dashboard.BranchesDashboardTreeSelectionHandler
import git4idea.ui.branch.dashboard.VcsLogNavigatable

/**
 * Carries a branch selection from the Branch tool window to the log of the project.
 *
 * The Git branch panel answers a click in one of two ways, and this handler gives the same two ways to the Branch tab: a
 * click can filter the log, and a click can scroll the log to the branch. The mode comes from the branch settings menu,
 * which is the same menu in both panels, so one switch serves both.
 *
 * The log is found at the moment of the click, not when the panel is built. A project can create, dispose and recreate
 * its log, and a handler that captured one would write into a log that no longer exists.
 */
internal class PandaGitBranchSelectionHandler(
  private val project: Project,
) : BranchesDashboardTreeSelectionHandler {
  /**
   * A single click does nothing; a double click filters the log.
   *
   * The platform binds the branch-filter action to a double click and to Enter inside the tree, and that action calls
   * [filterBy] without asking for a mode. Leaving the mode unset makes a single click harmless, so browsing the tree
   * does not change the log, and only an explicit double click filters it.
   */
  override var selectionAction: BranchesDashboardTreeSelectionHandler.SelectionAction? = null

  /**
   * Filters the log by the selected branches.
   *
   * The branch list sends every selected branch name, so the log shows the commits of exactly those branches. A
   * repository filter joins in only when the panel groups by repository, because the selection then carries a
   * repository for each branch.
   */
  override fun filterBy(branches: List<String>, repositories: Set<GitRepository>) {
    withFilterUi { ui, logData ->
      val roots = rootsToFilter(repositories, logData.roots)
      ui.filterUi.filterBy(branches, roots)
    }
  }

  /** Scrolls the log to the selected branch or tag. */
  override fun navigateTo(navigatable: VcsLogNavigatable, focus: Boolean) {
    // A scroll needs the log graph, which PandaGit keeps switched off. A filter reaches the same branch, and the log
    // shows exactly its commits.
    val branchName = when (navigatable) {
      is VcsLogNavigatable.Branch -> navigatable.branchName
      is VcsLogNavigatable.Ref -> navigatable.refName
    }
    val repositories = listOfNotNull(navigatable.repository).toSet()
    filterBy(listOf(branchName), repositories)
  }

  /**
   * Runs [action] on the filter row of every log that the project shows.
   *
   * The log can live in more than one place at once: the Version Control tool window holds one, and an editor tab holds
   * another. A click on a branch must reach all of them, so the user never sees a log that ignores the selection.
   *
   * The action runs on the event dispatch thread, because the filter row belongs to the user interface. A project
   * without a log simply does nothing: a click then leaves the log as it is.
   */
  private fun withFilterUi(action: (MainVcsLogUi, com.intellij.vcs.log.data.VcsLogData) -> Unit) {
    runInEdt {
      if (project.isDisposed) {
        return@runInEdt
      }
      val manager = VcsProjectLog.getInstance(project).logManager ?: return@runInEdt
      val uis = manager.getLogUis().filterIsInstance<MainVcsLogUi>()
      for (ui in uis) {
        action(ui, manager.dataManager)
      }
    }
  }

  /**
   * The roots that the log should keep when the selection names some repositories.
   *
   * A selection that names every root is the same as no filter, so it sends none and the log keeps all roots.
   */
  private fun rootsToFilter(repositories: Set<GitRepository>, allRoots: Collection<VirtualFile>): List<VirtualFile>? {
    if (repositories.isEmpty()) {
      return null
    }
    if (!project.service<BranchesDashboardFilteringLogic>().filterByBranchAndRoot()) {
      return null
    }
    val roots = repositories.map { it.root }
    return roots.takeIf { !Comparing.haveEqualElements(allRoots, it) }
  }
}

/**
 * Replaces the branch filter of [this] filter row with [branches], and the root filter with [roots].
 *
 * A null [roots] removes the root filter, so the log reads every root of the project.
 */
internal fun VcsLogFilterUiEx.filterBy(branches: List<String>, roots: List<VirtualFile>?) {
  var newFilters: VcsLogFilterCollection = filters.without(VcsLogBranchLikeFilter::class.java)
  if (branches.isNotEmpty()) {
    newFilters = newFilters.with(VcsLogFilterObject.fromBranches(branches))
  }

  newFilters = newFilters.without(VcsLogRootFilter::class.java)
  if (roots != null) {
    newFilters = newFilters.with(VcsLogFilterObject.fromRoots(roots))
  }
  filters = newFilters
}
