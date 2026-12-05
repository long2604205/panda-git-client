// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.vcs.log.impl

import com.intellij.openapi.application.EdtImmediate
import com.intellij.openapi.application.UiImmediate
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.platform.util.coroutines.childScope
import com.intellij.platform.vcs.impl.shared.ui.ToolWindowLazyContent
import com.intellij.util.ContentUtilEx
import com.intellij.util.asSafely
import com.intellij.util.concurrency.annotations.RequiresEdt
import com.intellij.vcs.log.Hash
import com.intellij.vcs.log.VcsLogDataPack
import com.intellij.vcs.log.VcsLogFilterCollection
import com.intellij.vcs.log.VcsLogListener
import com.intellij.vcs.log.VcsLogProvider
import com.intellij.vcs.log.VcsLogUi
import com.intellij.vcs.log.impl.VcsLogNavigationUtil.showCommit
import com.intellij.vcs.log.impl.VcsLogNavigationUtil.showCommitSync
import com.intellij.vcs.log.ui.MainVcsLogUi
import com.intellij.vcs.log.ui.VcsLogUiEx
import com.intellij.vcs.log.util.VcsLogUtil
import com.intellij.vcs.log.visible.filters.VcsLogFilterObject
import com.intellij.vcs.log.visible.filters.without
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import org.jetbrains.annotations.ApiStatus.Internal

internal class IdeVcsLogManager(
  project: Project,
  parentCs: CoroutineScope,
  private val mainUiHolderState: StateFlow<IdeVcsProjectLog.MainUiHolder?>,
  uiProperties: VcsLogProjectTabsProperties,
  logProviders: Map<VirtualFile, VcsLogProvider>,
  errorHandler: ((VcsLogErrorHandler.Source, Throwable) -> Unit)?,
) : VcsLogManager(project, parentCs, uiProperties, logProviders, getProjectLogName(logProviders),
                  VcsLogSharedSettings.isIndexSwitchedOn(project), errorHandler) {
  private val tabsManager = VcsLogTabsManager(project, uiProperties, this)

  private lateinit var mainUiCs: CoroutineScope

  private val mainUiState = MutableStateFlow<MainVcsLogUi?>(null)
  val mainUi: MainVcsLogUi? get() = mainUiState.value

  @RequiresEdt(generateAssertion = false /* IJPL-115548 */)
  fun createUi() {
    mainUiCs = cs.childScope("UI scope of $name", Dispatchers.UiImmediate)

    // need EDT because of immediate toolbar update
    mainUiCs.launch(Dispatchers.EdtImmediate) {
      mainUiHolderState.collect { holder ->
        if (holder != null) {
          val ui = createLogUi(getMainLogUiFactory(MAIN_LOG_ID, null))
          holder.installMainUi(this@IdeVcsLogManager, ui)
          mainUiState.value = ui
        }
        else {
          mainUiState.getAndUpdate { null }?.let {
            Disposer.dispose(it)
          }
        }
      }
    }

    tabsManager.createTabs()
  }

  @RequiresEdt(generateAssertion = false /* IJPL-115548 */)
  fun runInMainUi(consumer: (MainVcsLogUi) -> Unit) {
    val toolWindow = VcsLogContentUtil.getToolWindow(project)
    if (toolWindow == null) {
      VcsLogContentUtil.showLogIsNotAvailableMessage(project)
      return
    }

    val doRun = Runnable {
      VcsLogContentUtil.selectMainLog(toolWindow)
      // EDT because we want to execute immediately on button press, and it is handled via EDT
      mainUiCs.launch(Dispatchers.EdtImmediate) {
        val mainUi = mainUiState.filterNotNull().first()
        consumer(mainUi)
      }
    }

    if (!toolWindow.isVisible) {
      toolWindow.activate(doRun)
    }
    else {
      doRun.run()
    }
  }

  @RequiresEdt(generateAssertion = false /* IJPL-115548 */)
  fun openNewLogTab(location: VcsLogTabLocation, filters: VcsLogFilterCollection): MainVcsLogUi {
    return tabsManager.openAnotherLogTab(filters, location)
  }

  @RequiresEdt(generateAssertion = false /* IJPL-115548 */)
  fun openNewLogTab(filters: VcsLogFilterCollection): MainVcsLogUi {
    return tabsManager.openAnotherLogTab(filters, VcsLogTabLocation.TOOL_WINDOW)
  }

  override fun getLogUis(): List<VcsLogUi> {
    val tabsIds = tabsManager.getTabs()
    return super.getLogUis().filter { it.id in tabsIds }
  }

  // for statistics
  @Internal
  fun getLogUis(location: VcsLogTabLocation): List<MainVcsLogUi> {
    val tabsIds = tabsManager.getTabs(location)
    return getLogUis().asSequence().filter { it.id in tabsIds }.filterIsInstance<MainVcsLogUi>().toList()
  }

  /**
   * Find a persistent log UI of the given class managed by this manager in a default location
   */
  fun <U : VcsLogUi> findLogUi(clazz: Class<U>, select: Boolean, condition: (U) -> Boolean): U? {
    val toolWindow = VcsLogContentUtil.getToolWindow(project) ?: return null
    val tabsIds = tabsManager.getTabs(VcsLogTabLocation.TOOL_WINDOW)

    val ui = VcsLogContentUtil.findLogUi(toolWindow, clazz, select) {
      it.id in tabsIds && condition(it)
    }
    if (ui != null && select && !toolWindow.isVisible) {
      toolWindow.activate(null)
    }
    return ui
  }

  /**
   * Show a commit [hash] at [root] in a log tab matching a given [predicate].
   *
   * A product can move the log out of the tool window: PandaGit keeps it in an editor tab and leaves the tool window
   * with the console. The tool window lookup cannot see that tab, so it answers null, and the caller opens a new tab in
   * the tool window, which is the console. The editor tab is therefore asked first, and the tool window is the fallback
   * for a product that keeps the log there.
   */
  suspend fun showCommitInLogTab(
    hash: Hash,
    root: VirtualFile,
    requestFocus: Boolean,
    predicate: (MainVcsLogUi) -> Boolean,
  ): MainVcsLogUi? {
    if (!awaitContainsCommit(hash, root)) {
      return null
    }

    val editorUi = showCommitInEditorLog(hash, root, requestFocus, predicate)
    if (editorUi != null) {
      return editorUi
    }

    // At this point we know that commit exists in permanent graph.
    // Try finding it in the opened tabs or open a new tab if none has a matching filter.
    val window = VcsLogContentUtil.getToolWindow(project) ?: return null

    return tryShowCommitSync(window, hash, root, requestFocus, predicate)
           ?: showCommitInEmptyTab(window, hash, root, requestFocus, predicate)
  }

  /**
   * Shows the commit in a log that lives in an editor tab.
   *
   * A log in an editor tab is not a content of the tool window, so the tool window lookup cannot see it. The tab is
   * selected before the jump, because a jump on a hidden editor has nothing to draw.
   *
   * The branch filter of the log can hide the commit: a user who filtered by a branch, then opened the annotate of a
   * commit on another branch, asks for a commit that the log does not show. The jump then fails, and the filter is the
   * reason. The filter is dropped, and the jump runs again on the whole history. The wait between the two is real,
   * because the viewed pack is rebuilt asynchronously.
   */
  private suspend fun showCommitInEditorLog(
    hash: Hash,
    root: VirtualFile,
    requestFocus: Boolean,
    predicate: (MainVcsLogUi) -> Boolean,
  ): MainVcsLogUi? {
    val editors = FileEditorManager.getInstance(project).allEditors
    for (editor in editors) {
      val ui = VcsLogEditorUtil.findVcsLogUi(arrayOf(editor), MainVcsLogUi::class.java) ?: continue
      if (!predicate(ui)) continue
      if (!ui.mainComponent.isShowing) {
        // The log of a hidden editor has no valid pack, and the jump reads the pack.
        ui.refresher.setValid(true, false)
      }
      if (!ui.showCommit(hash, root, false)) {
        if (ui.filterUi.filters.get(VcsLogFilterCollection.BRANCH_FILTER) == null) continue
        ui.filterUi.filters = ui.filterUi.filters.without(VcsLogFilterCollection.BRANCH_FILTER)
        if (!awaitUnfilteredCommit(ui, hash, root)) continue
      }
      VcsLogEditorUtil.selectLogUi(project, ui)
      if (requestFocus) {
        ui.mainComponent.requestFocusInWindow()
      }
      return ui
    }
    return null
  }

  /**
   * Waits for the pack without filters, then shows the commit in it.
   *
   * The listener is removed after one call, so a log that never rebuilds leaves no listener behind. The wait ends at the
   * first pack without filters, which is the pack that the cleared state produces. The second jump uses the loading
   * variant, because the commit can sit outside the part of the history that the log already read.
   */
  private suspend fun awaitUnfilteredCommit(ui: MainVcsLogUi, hash: Hash, root: VirtualFile): Boolean {
    val unfiltered = CompletableDeferred<Unit>()
    val listener = object : VcsLogListener {
      override fun onChange(dataPack: VcsLogDataPack, refreshHappened: Boolean) {
        if (!dataPack.filters.isEmpty) return
        ui.removeLogListener(this)
        unfiltered.complete(Unit)
      }
    }
    ui.addLogListener(listener)
    unfiltered.await()
    return ui.showCommit(hash, root, false)
  }

  /**
   * Tries to show a commit in the given log tab only if some tab already contains the commit
   *
   * Tries the selected tab first, then the main tab, and then iterates the rest
   */
  private suspend fun tryShowCommitSync(
    toolWindow: ToolWindow,
    hash: Hash,
    root: VirtualFile,
    requestFocus: Boolean,
    predicate: (MainVcsLogUi) -> Boolean,
  ): MainVcsLogUi? {
    // if content was not created yet, we definitely won't find the commit immediately
    val contentManager = toolWindow.contentManagerIfCreated ?: return null

    fun VcsLogUiEx.showIfPossible(): MainVcsLogUi? =
      asSafely<MainVcsLogUi>()
        ?.takeIf(predicate)
        ?.takeIf {
          if (!it.mainComponent.isShowing) {
            // since the ui is not visible, it needs to be validated to find the commit
            it.refresher.setValid(true, false)
          }
          it.showCommitSync(hash, root, false)
        }

    val selectedContent = contentManager.selectedContent
    val mainContent = VcsLogContentUtil.findMainLog(contentManager)

    if (selectedContent != null && selectedContent != mainContent) {
      val ui = VcsLogContentUtil.getLogUi(selectedContent.component)?.showIfPossible()
      if (ui != null) {
        toolWindow.activateOrShow(requestFocus)
        return ui
      }
    }

    if (mainContent != null) {
      ToolWindowLazyContent.initLazyContent(mainContent)
      val ui = mainUiState.filterNotNull().first().showIfPossible()
      if (ui != null) {
        contentManager.setSelectedContent(mainContent)
        toolWindow.activateOrShow(requestFocus)
        return ui
      }
    }

    for ((content, component) in contentManager.contentComponentSequence()) {
      if (content == mainContent || content == selectedContent) continue
      val ui = VcsLogContentUtil.getLogUi(component)?.showIfPossible()
      if (ui != null) {
        ContentUtilEx.selectContent(contentManager, component, false)
        toolWindow.activateOrShow(requestFocus)
        return ui
      }
    }

    return null
  }

  /**
   * Searches a commit in a tab without any filters
   *
   * Picks the first tab that has no filters or opens a new one
   * Tab lookup order is:
   * selected -> main -> existing -> new
   */
  private suspend fun showCommitInEmptyTab(
    toolWindow: ToolWindow,
    hash: Hash,
    root: VirtualFile,
    requestFocus: Boolean,
    predicate: (MainVcsLogUi) -> Boolean,
  ): MainVcsLogUi? {
    // will potentially init the content manager
    val contentManager = toolWindow.contentManager

    suspend fun VcsLogUiEx.showIfPossible(): MainVcsLogUi? =
      asSafely<MainVcsLogUi>()
        ?.takeIf { predicate(it) && it.filterUi.filters.isEmpty }
        ?.takeIf {
          it.showCommit(hash, root, false)
        }

    val selectedContent = contentManager.selectedContent
    val mainContent = VcsLogContentUtil.findMainLog(contentManager)

    if (selectedContent != null && selectedContent != mainContent) {
      val ui = VcsLogContentUtil.getLogUi(selectedContent.component)?.showIfPossible()
      if (ui != null) {
        toolWindow.activateOrShow(requestFocus)
        return ui
      }
    }

    if (mainContent != null) {
      ToolWindowLazyContent.initLazyContent(mainContent)
      val ui = mainUiState.filterNotNull().first().showIfPossible()
      if (ui != null) {
        contentManager.setSelectedContent(mainContent)
        toolWindow.activateOrShow(requestFocus)
        return ui
      }
    }

    contentManager.contentComponentSequence()
      .firstNotNullOfOrNull { (content, component) ->
        VcsLogContentUtil.getLogUi(component).asSafely<MainVcsLogUi>()
          ?.takeIf { predicate(it) && it.filterUi.filters.isEmpty }
          ?.let { component to it }
      }?.let { (component, ui) ->
        if (ui.showCommit(hash, root, false)) {
          ContentUtilEx.selectContent(contentManager, component, false)
          toolWindow.activateOrShow(requestFocus)
          return ui
        }
      }

    val ui = openNewLogTab(VcsLogTabLocation.TOOL_WINDOW, VcsLogFilterObject.EMPTY_COLLECTION)
    if (!ui.showCommit(hash, root, false)) return null

    toolWindow.activateOrShow(requestFocus)
    return ui
  }

  @RequiresEdt(generateAssertion = false /* IJPL-115548 */)
  override fun disposeUi() {
    Disposer.dispose(tabsManager)
    mainUiCs.cancel()
    mainUiState.getAndUpdate { null }?.let {
      Disposer.dispose(it)
    }
    super.disposeUi()
  }

  fun toolWindowShown(toolWindow: ToolWindow) {
    tabsManager.toolWindowShown(toolWindow)
  }
}

@Internal
fun getProjectLogName(logProviders: Map<VirtualFile, VcsLogProvider>): String {
  return "Vcs Project Log for " + VcsLogUtil.getProvidersMapText(logProviders)
}

private fun ToolWindow.activateOrShow(requestFocus: Boolean) {
  if (requestFocus) {
    activate(null, true, true)
  }
  else {
    show()
  }
}
