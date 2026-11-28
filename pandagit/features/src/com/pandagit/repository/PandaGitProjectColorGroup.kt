// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.ProjectWindowCustomizerService
import com.intellij.ide.RecentProjectIconHelper
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.ui.ColorChooserService
import com.intellij.ui.ColorUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBPoint
import java.nio.file.Path

/**
 * The colours that a project can take, as a submenu of the Repository tool window context menu.
 *
 * The colours are the ones of the recent project list: the same nine names, the same sample icons, and the same
 * "Current" mark.
 *
 * The colour of a project that the IDE holds open lives in the project, in `ProjectColorInfoManager`, and the recent
 * project list keeps a copy. The platform action writes the project value first and the copy second, so this group runs
 * the same two steps. Writing only the copy would leave the project on its old colour, because the window reads the
 * project value.
 */
internal class PandaGitProjectColorGroup(
  private val projectPath: String,
  private val projectName: String,
  private val project: Project,
) : DefaultActionGroup(), DumbAware {
  init {
    // A popup group opens its own submenu, which keeps the nine colours out of the main menu.
    templatePresentation.isPopupGroup = true
    templatePresentation.isHideGroupIfEmpty = true
  }

  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun update(event: AnActionEvent) {
    event.presentation.text = PandaGitRepositoryBundle.message("repository.action.change.color")
    val path = pathOf() ?: return
    event.presentation.icon = RecentProjectIconHelper.generateNewProjectIcon(
      path, true, projectName = "", colorIndex = null, size = 14,
    )
    event.presentation.putClientProperty(ActionUtil.SHOW_ICON_IN_MAIN_MENU, true)
  }

  override fun getChildren(event: AnActionEvent?): Array<AnAction> {
    val path = pathOf() ?: return AnAction.EMPTY_ARRAY
    val colours = COLORS.map { (title, index) ->
      PandaGitProjectColorAction(path, COLOR_TITLES.getValue(title), index, projectName, project)
    }
    return (colours + Separator() + PandaGitCustomColorAction(path, projectName, project)).toTypedArray()
  }

  private fun pathOf(): Path? {
    return try {
      Path.of(projectPath)
    }
    catch (_: Exception) {
      null
    }
  }

  private companion object {
    /**
     * The nine colours of the recent project list, with the index that the list uses for each.
     *
     * The indexes follow the palette of the list, not its order: Grass comes before Ocean in the menu but holds a later
     * index. Copying the pairs keeps the two menus in step.
     */
    val COLORS: List<Pair<String, Int>> = listOf(
      "Amber" to 0,
      "Rust" to 1,
      "Olive" to 2,
      "Grass" to 8,
      "Ocean" to 7,
      "Sky" to 3,
      "Cobalt" to 4,
      "Violet" to 6,
      "Plum" to 5,
    )

    /**
     * The label of every colour, written here rather than read from a platform bundle.
     *
     * The platform keeps these labels in a bundle of its own, and a bundle of another module is not a stable contract:
     * a missing key shows its raw id, which is what a menu must never show.
     */
    val COLOR_TITLES: Map<String, String> = COLORS.associate { (title, _) -> title to title }
  }
}

/**
 * Gives the project of the row one of the colours of the recent project list.
 *
 * The platform service owns both halves of the change: it drops the cached colour of the path, because the cache check
 * does not look at the colour, and it writes the new value where the window reads it. The recent project list then takes
 * its copy, so the row shows the new colour and a project that opens later starts with it.
 */
internal class PandaGitProjectColorAction(
  private val projectPath: Path,
  private val title: String,
  private val index: Int,
  private val projectName: String,
  private val project: Project,
) : AnAction(
  title,
  "",
  RecentProjectIconHelper.generateNewProjectIcon(projectPath, true, projectName = projectName, colorIndex = index, size = 16),
), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

  override fun update(event: AnActionEvent) {
    event.presentation.text = if (currentIndex() == index) {
      PandaGitRepositoryBundle.message("repository.action.color.current", title)
    }
    else {
      title
    }
  }

  override fun actionPerformed(event: AnActionEvent) {
    chooseProjectColor(project, projectPath, index)
  }

  /** The colour index that the project holds now, or `null` when the project holds none. */
  private fun currentIndex(): Int? {
    return ProjectWindowCustomizerService.getInstance()
      .getCurrentProjectColorIndex(project)
      ?.takeIf { it >= 0 }
  }
}

/** The colour picker of the platform, for a colour outside the nine. */
internal class PandaGitCustomColorAction(
  private val projectPath: Path,
  private val projectName: String,
  private val project: Project,
) : AnAction(
  PandaGitRepositoryBundle.message("repository.action.custom.color"),
  "",
  RecentProjectIconHelper.generateNewProjectIcon(projectPath, true, projectName = projectName, colorIndex = null, size = 16),
), DumbAware {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

  override fun actionPerformed(event: AnActionEvent) {
    val frame = IdeFocusManager.getInstance(project).lastFocusedFrame ?: return
    val customizer = ProjectWindowCustomizerService.getInstance()
    ColorChooserService.getInstance().showPopup(
      project = project,
      currentColor = customizer.getProjectColorToCustomize(project),
      listener = { color, _ ->
        if (color != null) {
          customizer.clearToolbarColorsAndInMemoryCache(project)
          customizer.setCustomProjectColor(project, color)
          RecentProjectIconHelper.refreshProjectIcon(projectPath)
          repaintFrame(project)
          frame.component.repaint()
        }
      },
      location = RelativePoint(frame.component, JBPoint(200, 30)),
    )
  }
}

/**
 * Writes one of the nine colours for [project].
 *
 * The order matters. The cached colour goes first, because the icon is built from it. The new index goes next, and the
 * recent project list is told last, so the copy that the row reads matches the value that the window shows.
 */
private fun chooseProjectColor(project: Project, projectPath: Path, index: Int) {
  val customizer = ProjectWindowCustomizerService.getInstance()
  customizer.clearToolbarColorsAndInMemoryCache(project)
  customizer.setAssociatedColorsIndex(project, index)
  // The icon of a project is cached by path, and the cache check does not look at the colour: an icon that exists stays
  // valid. Dropping the entry is therefore the only way the new colour reaches the row.
  RecentProjectIconHelper.refreshProjectIcon(projectPath)
  repaintFrame(project)
}

/** Repaints the frame of [project], so the toolbar takes the new colour at once. */
private fun repaintFrame(project: Project) {
  WindowManager.getInstance().getIdeFrame(project)?.component?.repaint()
}
