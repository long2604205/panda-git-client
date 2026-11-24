// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.icons.AllIcons
import com.intellij.ide.FrameStateListener
import com.intellij.ide.RecentProjectsManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.MessageDialogBuilder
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
import javax.swing.Icon
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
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
   */
  private fun open(item: PandaGitRepositoryItem) {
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
      if (!item.isOpen) {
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
      val row = indexAt(event) ?: return
      markTarget(row)
      val item = model.getElementAt(row)
      val popup = JPopupMenu()
      popup.add(menuItem(PandaGitRepositoryBundle.message("repository.action.open")) { open(item) })
      if (item.isOpen) {
        popup.add(menuItem(PandaGitRepositoryBundle.message("repository.action.close")) { closeProject(item) })
      }
      popup.addSeparator()
      popup.add(menuItem(PandaGitRepositoryBundle.message("repository.action.remove")) { remove(item) })
      popup.show(list, event.x, event.y)
    }

    private fun menuItem(text: String, action: () -> Unit): JMenuItem {
      return JMenuItem(text).apply {
        addActionListener { action() }
      }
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
      closeLabel.isVisible = value.isOpen && marked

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
    get() = AllIcons.Toolwindows.Repositories

  override fun init(toolWindow: ToolWindow) {
    toolWindow.setStripeTitleProvider {
      PandaGitRepositoryBundle.message("repository.stripe.title")
    }
  }
}
