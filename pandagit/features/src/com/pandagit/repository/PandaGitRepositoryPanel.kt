// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.icons.AllIcons
import com.intellij.ide.FrameStateListener
import com.intellij.ide.ProjectColorChangeListener
import com.intellij.ide.ProjectWindowCustomizerService
import com.intellij.ide.RecentProjectsManager
import com.intellij.ide.actions.RevealFileAction
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionPopupMenu
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.EmptyAction
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.addKeyboardAction
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ClickListener
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.dsl.gridLayout.GridLayout
import com.intellij.ui.dsl.gridLayout.HorizontalAlign
import com.intellij.ui.dsl.gridLayout.UnscaledGaps
import com.intellij.ui.dsl.gridLayout.VerticalAlign
import com.intellij.ui.dsl.gridLayout.builders.RowsGridBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.AccessibleContextUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Icon
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListModel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants

/**
 * The Repository tool window of PandaGit: the recent projects, newest first.
 *
 * A row carries two states and one action. Hover marks the row under the mouse, and the row of the project that owns
 * the focused frame keeps the strongest mark while another project holds the focus. A double click opens a row, and the
 * row of an open project shows a button that closes that project.
 *
 * The list never selects a row. A selection would leave a highlight behind after the mouse leaves, and it would fight
 * the mark of the open project for the same colour. A click and a key act on a row that this panel tracks, so the
 * keyboard still works without a selection.
 *
 * The list follows the Welcome screen. [com.intellij.ide.RecentProjectListActionProvider] names a row, and the platform
 * action opens the project, so a project opened here also updates the recent project state.
 */
internal class PandaGitRepositoryPanel(
  private val project: Project,
) : JPanel(BorderLayout()), Disposable {
  private val model = CollectionListModel<PandaGitRepositoryItem>()

  /**
   * A list that never selects a row and whose rows take the width of the viewport.
   *
   * Selection is switched off at the source, because `JList` selects on a press whatever the selection model says. The
   * width override makes a row background cover the whole panel.
   */
  private val list = object : JBList<PandaGitRepositoryItem>(model) {
    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun setSelectedIndex(index: Int) {}

    override fun setSelectionInterval(anchor: Int, lead: Int) {}

    override fun addSelectionInterval(anchor: Int, lead: Int) {}

    override fun setSelectionMode(mode: Int) {}
  }

  private val renderer = RowRenderer()
  private val busConnection = ApplicationManager.getApplication().messageBus.connect(this)

  /** The row that a key acts on. A hover moves it, and so does an arrow key. */
  private var targetIndex: Int = -1

  @Volatile
  private var refreshScheduled = false

  @Volatile
  private var disposed = false

  /** The paths, the open state, and the focus of the last rebuild, so a frame event that changes none of them is free. */
  private var lastSignature: String? = null

  init {
    list.cellRenderer = renderer
    list.emptyText.text = PandaGitRepositoryBundle.message("repository.empty.text")
    list.accessibleContext.accessibleName = PandaGitRepositoryBundle.message("repository.accessible.name")
    list.setExpandableItemsEnabled(false)

    val scrollPane = JBScrollPane(
      list,
      ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
      ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    )
    scrollPane.border = JBUI.Borders.empty()
    add(scrollPane, BorderLayout.CENTER)

    HoverMouseListener().install()
    CloseProjectClickListener().installOn(list)

    object : DoubleClickListener() {
      override fun onDoubleClick(event: MouseEvent): Boolean {
        val index = indexAt(event) ?: return false
        open(model.getElementAt(index))
        return true
      }
    }.installOn(list)

    list.addKeyboardAction(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)) { openTarget() }
    list.addKeyboardAction(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0)) { removeTarget() }
    list.addKeyboardAction(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0)) { moveTarget(-1) }
    list.addKeyboardAction(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0)) { moveTarget(1) }
    PopupMouseListener().install()
    // A press must not steal the keyboard target from the row that the mouse points at.
    list.addMouseListener(object : MouseAdapter() {
      override fun mousePressed(event: MouseEvent) {
        markTarget(indexAt(event))
      }
    })

    busConnection.subscribe(RecentProjectsManager.RECENT_PROJECTS_CHANGE_TOPIC, object : RecentProjectsManager.RecentProjectsChange {
      override fun change() {
        scheduleRefresh()
      }
    })
    // A colour change writes the recent project state but does not report a recent project change, so the row would keep
    // the old icon. This topic carries the path that changed, and the row redraws with the new colour.
    busConnection.subscribe(ProjectWindowCustomizerService.PROJECT_COLOR_CHANGE_TOPIC, object : ProjectColorChangeListener {
      override fun projectColorChanged(projectPath: String) {
        ApplicationManager.getApplication().invokeLater {
          if (!disposed && !project.isDisposed) {
            lastSignature = null
            refresh()
          }
        }
      }
    })
    busConnection.subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
      override fun projectClosed(project: Project) {
        scheduleRefresh()
      }
    })
    busConnection.subscribe(FrameStateListener.TOPIC, object : FrameStateListener {
      override fun onFrameActivated(frame: IdeFrame) {
        scheduleRefresh()
      }

      override fun onFrameDeactivated(frame: IdeFrame) {
        scheduleRefresh()
      }
    })

    scheduleRefresh()
  }

  override fun dispose() {
    disposed = true
    busConnection.disconnect()
  }

  /**
   * Rebuilds the list on the EDT, and keeps the target row on the same project.
   *
   * Several messages can ask for a refresh in the same event, so one task serves them all.
   */
  private fun scheduleRefresh() {
    if (refreshScheduled) {
      return
    }
    refreshScheduled = true
    ApplicationManager.getApplication().invokeLater {
      refreshScheduled = false
      if (disposed || project.isDisposed) {
        return@invokeLater
      }
      refresh()
    }
  }

  private fun refresh() {
    val items = PandaGitRepositoryItem.collect()
    val signature = items.joinToString("\u0000") { item ->
      "${item.path}\u0001${item.isOpen}\u0001${item.isActive}"
    }
    if (signature == lastSignature) {
      // Nothing the panel shows has changed, so a repeated frame event keeps the row that the user points at.
      return
    }
    val targetPath = model.getElementAtOrNull(targetIndex)?.path
    lastSignature = signature
    model.replaceAll(items)

    // The rebuild replaces every row, so an index from the old list addresses a different project. The hover is dropped
    // after the model is built, because the events that `replaceAll` fires lay the rows out and would keep a mark set
    // before them.
    renderer.hoveredIndex = -1
    targetIndex = items.indexOfFirst { it.path == targetPath }.takeIf { it >= 0 }
                   ?: if (items.isEmpty()) -1 else 0
    list.repaint()
  }

  private fun openTarget() {
    val item = model.getElementAtOrNull(targetIndex) ?: return
    open(item)
  }

  private fun removeTarget() {
    val item = model.getElementAtOrNull(targetIndex) ?: return
    remove(item)
  }

  private fun moveTarget(delta: Int) {
    val size = model.size
    if (size == 0) {
      return
    }
    val current = if (targetIndex in 0 until size) targetIndex else 0
    markTarget((current + delta).coerceIn(0, size - 1))
    list.ensureIndexIsVisible(targetIndex)
  }

  /** Makes [index] the row that a key acts on, or drops the target when the index addresses no row. */
  private fun markTarget(index: Int?) {
    targetIndex = if (index != null && index >= 0 && index < model.size) index else -1
  }

  /** The row under [event], or `null` when the point misses every row. */
  private fun indexAt(event: MouseEvent): Int? {
    val index = list.locationToIndex(event.point)
    if (index < 0) {
      return null
    }
    val bounds = list.getCellBounds(index, index) ?: return null
    return if (bounds.contains(event.point)) index else null
  }

  /**
   * Opens [item] the way the Welcome screen does, so the recent project state stays correct.
   *
   * The platform action closes the project of the event and opens the target, unless the user holds a modifier.
   * A double click in this list therefore switches to the project of the row.
   *
   * A path that holds no Git repository is refused before the open runs. PandaGit reads a repository, so a plain folder
   * would open into an empty window with no branch tree and no history, which reads as a broken product rather than as
   * the wrong folder. The check reads the folder itself, because the project is not open yet and its repositories cannot
   * be listed.
   */
  private fun open(item: PandaGitRepositoryItem) {
    if (!isGitRepository(item.path)) {
      Messages.showWarningDialog(
        list,
        PandaGitRepositoryBundle.message("repository.dialog.not.a.repository.message", escape(item.name)),
        PandaGitRepositoryBundle.message("repository.dialog.not.a.repository.title"),
      )
      return
    }
    val dataContext = SimpleDataContext.builder()
      .add(CommonDataKeys.PROJECT, project)
      .add(PlatformCoreDataKeys.CONTEXT_COMPONENT, list)
      .build()
    val event = AnActionEvent.createEvent(item.action, dataContext, null, ActionPlaces.TOOLWINDOW_CONTENT, ActionUiKind.NONE, null)
    ActionUtil.performAction(item.action, event)
  }

  private fun closeProject(item: PandaGitRepositoryItem) {
    val openProject = item.project ?: return
    ProjectManager.getInstance().closeAndDispose(openProject)
  }

  private fun remove(item: PandaGitRepositoryItem) {
    val remove = MessageDialogBuilder.yesNo(
      PandaGitRepositoryBundle.message("repository.dialog.remove.title"),
      PandaGitRepositoryBundle.message("repository.dialog.remove.message", escape(item.name)),
    ).ask(list)
    if (remove) {
      RecentProjectsManager.getInstance().removePath(item.path)
    }
  }

  /**
   * Whether [path] holds a Git repository.
   *
   * The check walks up from the folder, because a nested folder belongs to the repository above it. A `.git` directory
   * marks a normal clone, and a `.git` file marks a worktree or a submodule. Both are accepted.
   */
  private fun isGitRepository(path: String): Boolean {
    var candidate = Path.of(path).toAbsolutePath().normalize()
    if (!Files.isDirectory(candidate)) {
      return false
    }
    while (true) {
      val dotGit = candidate.resolve(".git")
      if (Files.isDirectory(dotGit) || Files.isRegularFile(dotGit)) {
        return true
      }
      candidate = candidate.parent ?: return false
    }
  }

  /** MessageFormat reads a single quote as the start of a quoted section, so the name needs its quotes doubled. */
  private fun escape(text: String): String = text.replace("'", "''")

  /**
   * Marks the row under the mouse, and clears the mark as soon as the pointer leaves a row.
   *
   * `JList.locationToIndex` answers the nearest row even for a point below the last row, so the index alone cannot tell
   * a hover from a miss. The cell bounds decide, and a point outside them clears the mark. The platform listener is not
   * used for this, because it keeps the nearest row marked while the pointer sits in the empty space of the list.
   */
  private inner class HoverMouseListener : MouseAdapter() {
    fun install() {
      list.addMouseMotionListener(this)
      list.addMouseListener(this)
    }

    override fun mouseMoved(event: MouseEvent) {
      update(event)
    }

    override fun mouseDragged(event: MouseEvent) {
      update(event)
    }

    override fun mouseEntered(event: MouseEvent) {
      update(event)
    }

    override fun mouseExited(event: MouseEvent) {
      setHovered(null)
    }

    private fun update(event: MouseEvent) {
      setHovered(indexAt(event))
    }
  }

  /** Sets the hovered row, and the target that a key acts on. */
  private fun setHovered(index: Int?) {
    list.cursor = if (index != null) {
      Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    else {
      Cursor.getDefaultCursor()
    }
    val hovered = index ?: -1
    if (renderer.hoveredIndex == hovered && (index == null || targetIndex == index)) {
      return
    }
    renderer.hoveredIndex = hovered
    if (index != null) {
      markTarget(index)
    }
    list.repaint()
  }

  /**
   * Closes the project of a row when the click lands on the close button of that row.
   *
   * The renderer draws the button, so this listener owns its hit area. A click elsewhere stays for the double click
   * listener.
   */
  private inner class CloseProjectClickListener : ClickListener() {
    override fun onClick(event: MouseEvent, clickCount: Int): Boolean {
      if (clickCount != 1 || event.button != MouseEvent.BUTTON1) {
        return false
      }
      val row = indexAt(event) ?: return false
      val item = model.getElementAt(row)
      if (!item.isOpen || item.isActive) {
        return false
      }
      val bounds = closeButtonBounds(row) ?: return false
      if (!bounds.contains(event.point)) {
        return false
      }
      closeProject(item)
      return true
    }
  }

  private inner class PopupMouseListener : MouseAdapter() {
    fun install() {
      list.addMouseListener(this)
    }

    override fun mousePressed(event: MouseEvent) {
      showPopupIfNeeded(event)
    }

    override fun mouseReleased(event: MouseEvent) {
      showPopupIfNeeded(event)
    }

    private fun showPopupIfNeeded(event: MouseEvent) {
      if (!event.isPopupTrigger) {
        return
      }
      val row = indexAt(event)
      if (row == null) {
        // A right click below the last row belongs to the empty space of the list, and its only action is to add a
        // project, the same way File > Open does.
        markTarget(null)
        emptySpacePopup().component.show(list, event.x, event.y)
        return
      }
      markTarget(row)
      val item = model.getElementAt(row)
      popupFor(item).component.show(list, event.x, event.y)
    }

    /**
     * The menu of the empty space: one entry that adds a project.
     *
     * The entry is an action of this panel, not a platform action, because the platform action for "Open" carries the
     * label and the icon of the Welcome screen. A menu of one item should name its one job.
     */
    private fun emptySpacePopup(): ActionPopupMenu {
      val group = DefaultActionGroup()
      group.add(AddProjectAction())
      return ActionManager.getInstance().createActionPopupMenu(ActionPlaces.WELCOME_SCREEN, group)
    }

    /**
     * Builds the menu with the platform, so it takes the colours, the fonts, the icons and the shortcuts of the theme.
     *
     * A plain `JPopupMenu` would draw itself with the look of the system and stand out against every other menu of the
     * IDE. The actions are platform actions, so a shortcut and a label stay consistent with the rest of the IDE.
     *
     * Removing a project that the IDE holds open is refused. The row would leave a window on screen with no entry in the
     * list, and the user would have no way back to it. The menu greys the item out, which says why.
     */
    private fun popupFor(item: PandaGitRepositoryItem): ActionPopupMenu {
      val group = DefaultActionGroup()
      group.add(OpenProjectAction(item))
      group.addSeparator()
      group.add(OpenInGroup(item))
      // The colour and the icon belong to a project that the IDE holds open, because both are written against the
      // project that runs. A row of a closed project shows neither, so the menu never offers a change that would reach
      // the wrong project.
      if (item.isOpen) {
        group.addSeparator()
        group.add(PandaGitProjectColorGroup(item.path, item.name, item.project ?: project))
        group.add(ChangeIconAction(item))
      }
      group.addSeparator()
      group.add(RemoveProjectAction(item))
      // The place of the recent project list, so the menu takes the same font, padding and hover colour as the menu of
      // that list. A generic popup place would use the larger padding of a toolbar popup.
      return ActionManager.getInstance().createActionPopupMenu(ActionPlaces.WELCOME_SCREEN, group)
    }

    /**
     * The "Open in" submenu: the places that open the folder of the row outside the IDE.
     *
     * The entries act on the path of the row, so a project that is not open has the same behaviour as one that is. The
     * submenu keeps the main menu short, the way the "Open in" menu of the editor does.
     */
    private inner class OpenInGroup(private val item: PandaGitRepositoryItem) : DefaultActionGroup(
      PandaGitRepositoryBundle.message("repository.action.open.in"),
      true,
    ) {
      init {
        templatePresentation.icon = AllIcons.Actions.MenuOpen
        templatePresentation.isHideGroupIfEmpty = true
      }

      override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

      override fun getChildren(event: AnActionEvent?): Array<AnAction> {
        return arrayOf(OpenInExplorerAction(item), OpenTerminalAction(item))
      }
    }

    /**
     * Opens the folder of the row in the file manager of the system.
     *
     * The action works on the path, so a project that is not open has the same behaviour as one that is: the file
     * manager opens the folder without the IDE opening the project.
     */
    private inner class OpenInExplorerAction(private val item: PandaGitRepositoryItem) : AnAction(
      PandaGitRepositoryBundle.message("repository.action.open.explorer"),
      null,
      null,
    ) {
      override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

      override fun actionPerformed(event: AnActionEvent) {
        val directory = java.nio.file.Path.of(item.path).toFile()
        if (!directory.exists()) {
          return
        }
        RevealFileAction.openFile(directory)
      }
    }

    /**
     * Opens a terminal of the IDE in the folder of the row.
     *
     * The terminal belongs to the terminal tool window, and its shell starts in the folder of the row. A row that is not
     * open has no `Project`, and the terminal service needs one, so the tab is created in the project of this frame and
     * its shell starts in the folder that the row names.
     *
     * A repository inside WSL has a Windows path of the form `\\wsl$\\<distro>\\...`, and a terminal started with that
     * path opens a Windows shell in a remote folder, where the tools of the repository do not exist. The distribution is
     * therefore read from the path, and the shell starts inside that distribution, in the path without the UNC prefix.
     */
    private inner class OpenTerminalAction(private val item: PandaGitRepositoryItem) : AnAction(
      PandaGitRepositoryBundle.message("repository.action.open.terminal"),
      null,
      AllIcons.Debugger.Console,
    ) {      override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

      override fun actionPerformed(event: AnActionEvent) {
        val target = item.project ?: project
        if (target.isDisposed) {
          return
        }
        val builder = TerminalToolWindowTabsManager.getInstance(target).createTabBuilder()
        val linuxPath = wslLinuxPath(item.path)
        if (linuxPath != null) {
          // A working directory alone leaves the shell of Windows in place. The shell has to be `wsl.exe` for the
          // distribution, and the directory is then handed to it: the Windows path is not a directory of that shell.
          builder
            .shellCommand(listOf("wsl.exe", "--distribution", linuxPath.distribution, "--cd", linuxPath.path))
            .workingDirectory(null)
        }
        else {
          builder.workingDirectory(item.path)
        }
        builder.tabName(item.name).createTab()
      }

      /** The path of [path] inside its WSL distribution, and the name of that distribution. */
      private fun wslLinuxPath(path: String): WslTarget? {
        if (!com.intellij.execution.wsl.WslPath.isWslUncPath(path)) {
          return null
        }
        val distribution =
          com.intellij.execution.wsl.WslPath.getDistributionByWindowsUncPath(path) ?: return null
        val linuxPath = distribution.getWslPath(java.nio.file.Path.of(path)) ?: return null
        return WslTarget(distribution.msId, linuxPath)
      }

      /** A directory inside a WSL distribution, and the distribution it belongs to. */
      private inner class WslTarget(val distribution: String, val path: String)
    }

    /**
     * Opens the project picker, the way File > Open does.
     *
     * A user who right clicks the empty space asks for another project, so the action runs the platform action of the
     * File menu, and the outcome is the same dialog.
     */
    private inner class AddProjectAction : AnAction(
      PandaGitRepositoryBundle.message("repository.action.add"),
      null,
      AllIcons.Actions.MenuOpen,
    ) {
      override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

      override fun actionPerformed(event: AnActionEvent) {
        val open = ActionManager.getInstance().getAction(OPEN_PROJECT_FILE_ACTION_ID) ?: return
        val context = SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project)
        open.actionPerformed(AnActionEvent.createFromAnAction(open, null, ActionPlaces.WELCOME_SCREEN, context))
      }
    }

    /**
     * Opens the icon dialog of the project of the row.
     *
     * The platform action reads its project from the tree of the Welcome screen, and this panel holds a list. The action
     * therefore runs with the project of the row as its context, so the dialog edits that project.
     */
    private inner class ChangeIconAction(private val item: PandaGitRepositoryItem) : AnAction(
      PandaGitRepositoryBundle.message("repository.action.set.icon"),
      null,
      AllIcons.Actions.Edit,
    ) {
      override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

      override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = item.project != null
      }

      override fun actionPerformed(event: AnActionEvent) {
        val rowProject = item.project ?: return
        val changeIcon = ActionManager.getInstance().getAction(CHANGE_ICON_ACTION_ID) ?: return
        val context = SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, rowProject)
        changeIcon.actionPerformed(AnActionEvent.createFromAnAction(changeIcon, null, ActionPlaces.WELCOME_SCREEN, context))
      }
    }

    /** A platform action, taken by id, so this menu offers what the rest of the IDE offers. */
    private fun platformAction(actionId: String): AnAction {
      return ActionManager.getInstance().getAction(actionId) ?: EmptyAction.createEmptyAction(null, null, false)
    }
  }

  /**
   * Opens the project of the row, the way the Welcome screen does.
   *
   * The action is disabled for the project that already owns the focused frame: opening it would close and reopen the
   * same window, and the row already marks itself as the one in front.
   */
  private inner class OpenProjectAction(private val item: PandaGitRepositoryItem) : AnAction(
    PandaGitRepositoryBundle.message("repository.action.open"),
    null,
    AllIcons.Actions.MenuOpen,
  ) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
      event.presentation.isEnabled = !item.isActive
      event.presentation.description = if (item.isActive) {
        PandaGitRepositoryBundle.message("repository.action.open.disabled")
      }
      else {
        null
      }
    }

    override fun actionPerformed(event: AnActionEvent) {
      open(item)
    }
  }

  /** Closes the project of the row, which is legal for a project that the IDE holds open. */
  private inner class CloseProjectAction(private val item: PandaGitRepositoryItem) : AnAction(
    PandaGitRepositoryBundle.message("repository.action.close"),
    null,
    AllIcons.Actions.Cancel,
  ) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(event: AnActionEvent) {
      closeProject(item)
    }
  }

  /**
   * Removes the project of the row from the recent list.
   *
   * The action is disabled for a project that the IDE holds open: its row would leave a window on screen with no entry in
   * the list.
   */
  private inner class RemoveProjectAction(private val item: PandaGitRepositoryItem) : AnAction(
    PandaGitRepositoryBundle.message("repository.action.remove"),
    null,
    AllIcons.Actions.GC,
  ) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
      event.presentation.isEnabled = !item.isOpen
      event.presentation.description = if (item.isOpen) {
        PandaGitRepositoryBundle.message("repository.action.remove.disabled")
      }
      else {
        null
      }
    }

    override fun actionPerformed(event: AnActionEvent) {
      if (item.isOpen) {
        return
      }
      remove(item)
    }
  }

  /**
   * The bounds of the close button on [row].
   *
   * The renderer puts the button in the last column of the row and pads the row on both sides, so the hit area takes
   * that column and the padding to its right.
   */
  private fun closeButtonBounds(row: Int): Rectangle? {
    val bounds = list.getCellBounds(row, row) ?: return null
    val right = bounds.x + bounds.width
    return Rectangle(right - JBUI.scale(CLOSE_BUTTON_SIZE) - JBUI.scale(ROW_HORIZONTAL_PADDING), bounds.y,
                     JBUI.scale(CLOSE_BUTTON_SIZE) + JBUI.scale(ROW_HORIZONTAL_PADDING), bounds.height)
  }

  private inner class RowRenderer : JPanel(GridLayout()), ListCellRenderer<PandaGitRepositoryItem> {
    @Volatile
    var hoveredIndex: Int = -1

    private val projectIcon = JLabel()
    private val nameLabel = JBLabel()
    private val pathLabel = JBLabel().apply {
      font = JBFont.smallOrNewUiMedium()
    }
    private val branchLabel = JBLabel().apply {
      font = JBFont.smallOrNewUiMedium()
      icon = AllIcons.Vcs.Branch
      iconTextGap = JBUI.scale(4)
    }
    private val closeLabel = JLabel(AllIcons.Actions.Close).apply {
      horizontalAlignment = SwingConstants.CENTER
      toolTipText = PandaGitRepositoryBundle.message("repository.action.close")
    }
    private val textPanel = JPanel(VerticalLayout(3)).apply {
      isOpaque = false
      add(nameLabel)
      add(pathLabel)
      add(branchLabel)
    }

    init {
      isOpaque = true
      border = JBUI.Borders.empty(ROW_VERTICAL_PADDING, ROW_HORIZONTAL_PADDING)
      RowsGridBuilder(this)
        .cell(
          projectIcon,
          verticalAlign = VerticalAlign.TOP,
          gaps = UnscaledGaps(top = 2, left = 0, bottom = 0, right = 8),
        )
        .cell(textPanel, resizableColumn = true, horizontalAlign = HorizontalAlign.FILL)
        .cell(closeLabel)
    }

    override fun getListCellRendererComponent(
      list: JList<out PandaGitRepositoryItem>,
      value: PandaGitRepositoryItem,
      index: Int,
      isSelected: Boolean,
      cellHasFocus: Boolean,
    ): Component {
      val marked = value.isActive || index == hoveredIndex
      background = rowBackground(value, index)
      nameLabel.foreground = if (marked) UIUtil.getListForeground() else UIUtil.getLabelForeground()
      val detailColor = if (marked) UIUtil.getLabelInfoForeground() else UIUtil.getContextHelpForeground()

      projectIcon.icon = value.icon
      nameLabel.text = value.name
      pathLabel.text = value.pathText
      pathLabel.foreground = detailColor
      branchLabel.isVisible = value.branchName != null
      branchLabel.text = value.branchName.orEmpty()
      branchLabel.foreground = detailColor
      // The close button is hidden for the project that owns the focused frame. A close would take the window away under
      // the pointer, and a fixed row would leave no mark of which project the window is. A background project keeps the
      // button, so a user can still close it from here.
      closeLabel.isVisible = value.isOpen && marked && !value.isActive

      toolTipText = value.pathText

      AccessibleContextUtil.setName(this, value.name)
      AccessibleContextUtil.setDescription(this, value.pathText)

      return this
    }

    /**
     * The background of a row.
     *
     * Three marks, in falling strength, so the eye can tell them apart:
     * - the project that owns the focused frame keeps a blue tint, and it stays while the mouse points elsewhere;
     * - the row under the mouse takes the plain hover colour of the theme;
     * - every other row keeps the list background.
     *
     * The keyboard target is not painted. A second colour for a row that the pointer does not touch would read as a
     * hover that never goes away, and the target only exists so that Enter and Delete reach a row.
     */
    private fun rowBackground(value: PandaGitRepositoryItem, index: Int): Color {
      if (value.isActive) {
        return JBColor.namedColor("RecentProject.activeRowBackground", JBColor(0xEAF1FB, 0x3B3F44))
      }
      if (index == hoveredIndex) {
        return JBUI.CurrentTheme.List.Hover.background(true)
      }
      return list.background
    }
  }

  private companion object {
    /** The id of the action that opens the project picker, the same one that the Welcome screen uses. */
    const val OPEN_PROJECT_FILE_ACTION_ID = "WelcomeScreen.OpenDirectoryProject"

    /** The id of the action that opens the custom icon dialog of a project. */
    const val CHANGE_ICON_ACTION_ID = "WelcomeScreen.ChangeProjectIcon"

    const val ROW_HORIZONTAL_PADDING = 8
    const val ROW_VERTICAL_PADDING = 6
    const val CLOSE_BUTTON_SIZE = 16
  }
}

/** The element at [index], or `null` when the index addresses no element. */
private fun <T> ListModel<T>.getElementAtOrNull(index: Int): T? {
  return if (index in 0 until size) getElementAt(index) else null
}

/**
 * Registers the Repository tool window.
 *
 * The tool window lists the recent projects of the application, so it ignores the default project of the platform.
 */
internal class PandaGitRepositoryToolWindowFactory : ToolWindowFactory, DumbAware {
  override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
    val panel = PandaGitRepositoryPanel(project)
    val content = ContentFactory.getInstance().createContent(panel, "", false)
    content.isCloseable = false
    content.setDisposer(panel)
    toolWindow.contentManager.addContent(content)
  }

  override suspend fun isApplicableAsync(project: Project): Boolean {
    return !project.isDefault && !project.isWelcomeProject()
  }

  override val icon: Icon
    get() = PandaGitRepositoryIcons.Repository

  override fun init(toolWindow: ToolWindow) {
    toolWindow.setStripeTitleProvider {
      PandaGitRepositoryBundle.message("repository.stripe.title")
    }
  }
}
