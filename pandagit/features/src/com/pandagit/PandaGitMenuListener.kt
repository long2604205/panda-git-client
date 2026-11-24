// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.ui.customization.CustomActionsSchema
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.EmptyAction

/**
 * Removes the IDE menus and toolbar entries that a Git client does not need.
 *
 * PandaGit shows a diff, a commit list, and a file tree. It does not edit code, so the edit, navigation, refactoring,
 * run, and tools menus only push the Git entries away from the first screen. The main toolbar loses the run widget, the
 * current file widget, and the search entry, and keeps the settings button.
 *
 * The listener runs when the frame exists, which is the first moment the bars can be changed.
 */
internal class PandaGitMenuListener : AppLifecycleListener {
  override fun appFrameCreated(commandLineArgs: List<String>) {
    val actionManager = ActionManager.getInstance()
    removeMainMenuGroups(actionManager)
    hideBarActions(actionManager)
  }

  private fun removeMainMenuGroups(actionManager: ActionManager) {
    val mainMenu = actionManager.getAction(MAIN_MENU_ID) as? DefaultActionGroup ?: return
    for (groupId in REMOVED_MENU_IDS) {
      val group = actionManager.getActionOrStub(groupId) ?: continue
      mainMenu.remove(group, actionManager)
    }
  }

  /**
   * Replaces a toolbar entry with [EmptyAction], which the toolbar never draws.
   *
   * `NewUiRunWidget` is a group, not a plain action: its children are built on every update, so removing it from the
   * toolbar group leaves the toolbar holding a stub that it resolves again. `ActionManager.replaceAction` swaps the
   * registration itself, so every reference to the id resolves to the empty action, wherever it sits in the tree.
   *
   * The bars then read the groups again. Without it the toolbar keeps the children it built before the replacement.
   */
  private fun hideBarActions(actionManager: ActionManager) {
    var replaced = false
    for (actionId in HIDDEN_BAR_ACTION_IDS) {
      if (actionManager.getAction(actionId) == null) {
        continue
      }
      actionManager.replaceAction(actionId, EmptyAction())
      replaced = true
    }
    if (replaced) {
      // The elements of a customised group are cached, so the bars have to build them again.
      for (groupId in BAR_GROUP_IDS) {
        CustomActionsSchema.getInstance().invalidateCustomizedActionGroup(groupId)
      }
      CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
    }
  }

  private companion object {
    const val MAIN_MENU_ID = "MainMenu"

    /**
     * The menu groups that leave the main menu bar.
     *
     * `File`, `View`, `Git`, `Window`, and `Help` stay: a Git client still opens a file, toggles a panel, runs a Git
     * command, switches a window, and reads the version.
     */
    val REMOVED_MENU_IDS = listOf(
      "EditMenu",
      "GoToMenu",
      "RefactoringMenu",
      "RunMenu",
      "ToolsMenu",
      "CodeMenu",
    )

    /**
     * The groups that shape the main toolbar and the editor navigation bar.
     *
     * Their customised wrappers cache the children, so they are the handles to drop that cache.
     */
    val BAR_GROUP_IDS = listOf(
      "MainToolbarLeft",
      "MainToolbarCenter",
      "MainToolbarRight",
      "NavBarToolBar",
      "NavBarToolBarOthers",
    )

    /**
     * The toolbar entries that PandaGit does not show.
     *
     * `NewUiRunWidget` draws the current file name with the run, debug, and overflow buttons of the new UI, and it is
     * the widget the toolbar shows. `ToolbarRunGroup` is the same widget on the navigation bar, and `RunToolbarWidgetAction`
     * is its older variant. `SearchEverywhere` opens the search popup, which a Git client never uses.
     * `SettingsEntryPoint` stays, so the settings stay one click away.
     */
    val HIDDEN_BAR_ACTION_IDS = listOf(
      "NewUiRunWidget",
      "ToolbarRunGroup",
      "RunToolbarWidgetAction",
      "SearchEverywhere",
      "SearchEverywhereNewToolbarAction",
      "SearchEverywhereComponent",
      "main.toolbar.Filename",
    )
  }
}
