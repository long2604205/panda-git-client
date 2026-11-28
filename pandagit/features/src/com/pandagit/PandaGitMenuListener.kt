// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.GeneralSettings
import com.intellij.ide.ui.MainMenuDisplayMode
import com.intellij.ide.ui.UISettings
import com.intellij.ide.ui.customization.CustomActionsSchema
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.EmptyAction
import com.intellij.openapi.updateSettings.impl.UpdateSettings
import com.intellij.openapi.util.registry.Registry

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
    pinOpenProjectToThisWindow()
    removeFindInFiles(actionManager)
    turnOffProjectGradient()
    putMainMenuAboveToolbar()
    turnOffUpdateCheck()
  }

  /**
   * Stops the IDE from checking for a platform update.
   *
   * A check reaches the JetBrains update server, and an available update offers to install itself. The install runs
   * `elevator.exe`, which asks Windows for administrator rights, so the user sees a system prompt to allow changes on the
   * device. PandaGit ships its own installer, and an update that replaced the installed files would take that installer
   * away, so a check has no use here.
   *
   * The plugin check goes with it, because it reaches the same server for the same purpose.
   */
  private fun turnOffUpdateCheck() {
    val settings = UpdateSettings.getInstance()
    if (settings.isCheckNeeded) {
      settings.isCheckNeeded = false
    }
    if (settings.isPluginsCheckNeeded) {
      settings.isPluginsCheckNeeded = false
    }
  }

  /**
   * Turns off the project gradient.
   *
   * The gradient paints a colour wash behind the project frame. PandaGit reads a diff and a history, and a wash behind
   * them lowers the contrast of the text that matters.
   *
   * The switch is a UI setting, not a registry key: `differentiateProjects` is the value that the
   * "Show Project Gradient" item reads and writes.
   */
  private fun turnOffProjectGradient() {
    val settings = UISettings.getInstance()
    if (settings.differentiateProjects) {
      settings.differentiateProjects = false
      settings.fireUISettingsChanged()
    }
  }

  /**
   * Puts the main menu above the main toolbar.
   *
   * The panel of this client is wide and flat, and a separate menu row keeps the menu where a user of a desktop
   * application looks for it, instead of behind a hamburger button.
   */
  private fun putMainMenuAboveToolbar() {
    val settings = UISettings.getInstance()
    if (settings.mainMenuDisplayMode != MainMenuDisplayMode.SEPARATE_TOOLBAR) {
      settings.mainMenuDisplayMode = MainMenuDisplayMode.SEPARATE_TOOLBAR
      settings.fireUISettingsChanged()
    }
  }

  /**
   * Makes every project open in the window that is already there.
   *
   * A new window asks the user a question about this window or a new one, and a Git client reads one repository at a
   * time. The answer is stored, so the question never comes again, and it is set before any project opens.
   */
  private fun pinOpenProjectToThisWindow() {
    GeneralSettings.getInstance().confirmOpenNewProject = GeneralSettings.OPEN_PROJECT_SAME_WINDOW
  }

  /**
   * Replaces the Find in Files action with an empty one, so Ctrl+Shift+F reaches nothing.
   *
   * A Git client reads a diff and a history, not the text of a source tree. The action would open an empty panel that
   * searches nothing, and its shortcut belongs to no other action.
   */
  private fun removeFindInFiles(actionManager: ActionManager) {
    if (actionManager.getAction(FIND_IN_FILES_ACTION_ID) == null) {
      return
    }
    actionManager.replaceAction(FIND_IN_FILES_ACTION_ID, EmptyAction())
    CustomActionsSchema.getInstance().invalidateCustomizedActionGroup("FindPopupGroup")
    CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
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

    /** The id of the action that opens the Find in Files panel. */
    const val FIND_IN_FILES_ACTION_ID = "FindInPath"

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
