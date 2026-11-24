// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.RecentProjectListActionProvider
import com.intellij.ide.RecentProjectsManager
import com.intellij.ide.ReopenProjectAction
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import javax.swing.Icon
import kotlin.io.path.invariantSeparatorsPathString

/**
 * One row of the Repository tool window: a recent project and what the row shows about it.
 *
 * The row keeps the platform action that opens the project, so a double click opens the project the same way the
 * Welcome screen does. PandaGit reads the list from [RecentProjectListActionProvider], because that provider resolves
 * the displayed name, the branch, and the icon of every recent project.
 */
internal class PandaGitRepositoryItem(
  @JvmField val action: ReopenProjectAction,
  @JvmField val path: String,
  @JvmField val name: String,
  @JvmField val pathText: String,
  @JvmField val branchName: String?,
  @JvmField val icon: Icon,
) {
  /** The open instance of the project, or `null` when nothing holds the project open. */
  @JvmField
  var project: Project? = null

  /** Whether the project owns the focused frame. */
  @JvmField
  var isActive: Boolean = false

  val isOpen: Boolean
    get() = project != null

  companion object {
    /**
     * The recent projects in the order that they joined the list, with the open state resolved.
     *
     * The open projects come from [ProjectManager], and the focused one from [ProjectUtil.getActiveProject]. The
     * platform list is ordered by the last activation, so [PandaGitRepositoryOrder] restores the insertion order.
     */
    fun collect(): List<PandaGitRepositoryItem> {
      val actions = RecentProjectListActionProvider.getInstance().getActionsWithoutGroups()
      val items = actions.mapNotNull { action ->
        val reopen = action as? ReopenProjectAction ?: return@mapNotNull null
        PandaGitRepositoryItem(
          action = reopen,
          path = reopen.projectPath,
          name = reopen.projectNameToDisplay,
          pathText = reopen.projectPathToDisplay.orEmpty(),
          branchName = reopen.branchName,
          icon = reopen.projectIcon,
        )
      }
      if (items.isEmpty()) {
        return items
      }

      val manager = RecentProjectsManager.getInstance()
      val openProjects = ProjectManager.getInstance().openProjects
      val openByPath = HashMap<String, Project>(openProjects.size)
      for (openProject in openProjects) {
        val path = manager.getProjectPath(openProject) ?: continue
        openByPath[path.invariantSeparatorsPathString] = openProject
      }
      val activeProject = ProjectUtil.getActiveProject()
      for (item in items) {
        item.project = openByPath[item.path]
        item.isActive = activeProject != null && item.project === activeProject
      }
      return PandaGitRepositoryOrder.sort(items)
    }
  }
}
