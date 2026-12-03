// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.GeneralSettings
import com.intellij.ide.ui.MainMenuDisplayMode
import com.intellij.ide.ui.UISettings
import com.intellij.ide.ui.customization.ActionUrl
import com.intellij.ide.ui.customization.CustomActionsSchema
import com.intellij.ide.ui.customization.CustomisedActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionStubBase
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.EmptyAction
import com.intellij.openapi.actionSystem.EmptyActionGroup
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.keymap.impl.ui.ActionsTreeUtil
import com.intellij.openapi.updateSettings.impl.UpdateSettings
import com.intellij.openapi.util.registry.Registry
import com.intellij.util.Alarm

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
    hideToolbarButtons(actionManager)
    hideMenuItemActions(actionManager)
    hideProjectViewActions(actionManager)
    keepOnlyFileAndDirectoryInNewMenu(actionManager)
    hideLogToolbarButtons(actionManager)
    hideWelcomeScreenEntries()
    removeWelcomeCopyButton()
    logToolbarGroups(actionManager)
    refreshBarsAfterStartup()
    pinOpenProjectToThisWindow()
    removeFindInFiles(actionManager)
    turnOffProjectGradient()
    putMainMenuAboveToolbar()
    turnOffUpdateCheck()
    turnOffEditorEmptyTextHints()
  }

  /**
   * Stops the platform from painting the editing shortcuts of an empty editor area.
   *
   * A project opens before the first file does, so the editor area is empty and the platform paints a list of editing
   * shortcuts there: Go to File, Recent Files, Navigation Bar, and the hint about dropping files. PandaGit opens on a
   * repository, a branch tree and a commit list, so every one of those shortcuts names something the product does not
   * show.
   *
   * `editor.paint.empty.text` is the switch the painter reads before it draws. With the switch off the area shows the
   * background of the theme and nothing else.
   */
  private fun turnOffEditorEmptyTextHints() {
    Registry.get("editor.paint.empty.text").setValue(false)
  }

  /**
   * Removes the menu entries that PandaGit does not use.
   *
   * The File menu carries a row of commands about settings, templates, local history and printing. A Git client reads a
   * repository, a diff and a commit list, so those rows only push the two commands that matter, Open and Settings,
   * further down. The View menu loses the lookups and the list of recent files, which belong to an editor session.
   *
   * The entries are removed from their parent group, not replaced by id. A leaf action is a `<reference>` in the XML, so
   * the parent holds a stub and `ActionManager.replaceAction` reaches it. A submenu is a `<group>` declared inline, so
   * the parent holds the action itself, and a replacement by id would leave that instance in place. Walking the two
   * menus and removing each match covers both forms.
   */
  private fun hideMenuItemActions(actionManager: ActionManager) {
    pruneAll(actionManager, HIDDEN_MENU_ACTION_IDS, PRUNED_MENU_IDS, HIDDEN_MENU_PARENT_GROUP_IDS)
  }

  /**
   * Makes the bars read their groups again once the window is up, and logs the result.
   *
   * The record that hides a toolbar button is written at frame creation, before the toolbar of the window is built, so
   * the first build already reads it. This late pass covers the case where the window is built first and the plugin
   * registers its action afterwards. The log line is the only evidence a headless build can give.
   *
   * The "New" submenu is rebuilt in the same pass, because its rows arrive from plugins that load after the frame. The
   * log toolbar is walked again too: its frame is created when the log tab opens, which is later than the frame of the
   * window, so a walk at startup reaches a group that the log has not read yet.
   */
  private fun refreshBarsAfterStartup(attemptsLeft: Int = LOG_TOOLBAR_PRUNE_ATTEMPTS) {
    Alarm(Alarm.ThreadToUse.SWING_THREAD, null).addRequest(Runnable {
      val actionManager = ActionManager.getInstance()
      keepOnlyFileAndDirectoryInNewMenu(actionManager)
      hideLogToolbarButtons(actionManager)
      CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
      logToolbarGroups(actionManager)
      if (attemptsLeft > 1) {
        refreshBarsAfterStartup(attemptsLeft - 1)
      }
    }, if (attemptsLeft == LOG_TOOLBAR_PRUNE_ATTEMPTS) REFRESH_DELAY_MILLIS else PRUNE_DELAY_MILLIS)
  }

  /**
   * Hides the toolbar buttons the way the "Customize Toolbar" dialog does.
   *
   * That dialog does not edit the toolbar group. It records an [ActionUrl] of the type [ActionUrl.DELETED] in
   * [CustomActionsSchema], and the toolbar drops the matching child while it builds the group. The record lives in the
   * settings, so it applies before the first build as well as after a rebuild.
   *
   * The path of the record follows the dialog: the root, the name of the toolbar, and the label of the side. The toolbar
   * matches a record by the *last* element and by the element after the root, so a hand-made record with the same
   * content is recognised and not written twice.
   *
   * @return true when a new record was added.
   */
  private fun hideToolbarButtons(actionManager: ActionManager): Boolean {
    val schema = CustomActionsSchema.getInstance()
    var added = false
    for ((groupId, groupLabel, actionId) in HIDDEN_TOOLBAR_BUTTONS) {
      // `root` and the toolbar title are the first two elements the dialog writes. The title is read from the bundle so
      // a translated IDE gets the same path.
      val groupPath = arrayListOf(ROOT_GROUP_NAME, ActionsTreeUtil.getMainToolbar(), groupLabel)
      // A record of the type `DELETED` is what this method wants, so an existing one is enough: a second startup must
      // not write the same record again.
      if (schema.getActions().any { url ->
          url.actionType == ActionUrl.DELETED && url.componentId == actionId && url.groupPath == groupPath
        }) {
        continue
      }
      // A record of another type for the same button cancels the record this method writes. `addAction` drops such a
      // pair, so the old record is removed here instead, and a user who put the button back by hand cannot win.
      val kept = schema.getActions().filterNot { url ->
        url.componentId == actionId && url.groupPath.lastOrNull() == groupLabel
      }
      if (kept.size != schema.getActions().size) {
        schema.setActions(kept)
      }
      schema.addAction(ActionUrl(groupPath, actionId, ActionUrl.DELETED,
                                 toolbarChildPosition(actionManager, groupId, actionId)))
      added = true
    }
    if (added) {
      schema.setCustomizationSchemaForCurrentProjects()
    }
    return added
  }

  /**
   * Reports the position of [actionId] in [groupId].
   *
   * The position is a fallback that a record uses when the instance match fails. An unknown position is reported as
   * [UNKNOWN_POSITION], which is past the end of any toolbar, so the fallback cannot remove the child that happens to sit
   * at a guessed index.
   */
  private fun toolbarChildPosition(actionManager: ActionManager, groupId: String, actionId: String): Int {
    val group = actionManager.getAction(groupId) as? DefaultActionGroup ?: return UNKNOWN_POSITION
    val index = group.getChildActionsOrStubs().indexOfFirst { child ->
      (if (child is ActionStubBase) child.id else actionManager.getId(child)) == actionId
    }
    return if (index < 0) UNKNOWN_POSITION else index
  }

  /**
   * Removes the entries in [hiddenIds] from every group named in [groupIds], and drops the caches of [cacheGroupIds].
   *
   * A group and its children can arrive after this listener runs. The framework registers the actions of a plugin while
   * it loads the plugin, and the toolbar of the window is built when the frame is shown, which is later than the frame
   * creation event. The walk therefore repeats for a short while, and stops on its own when nothing is left to remove.
   */
  private fun pruneAll(
    actionManager: ActionManager,
    hiddenIds: Set<String>,
    groupIds: List<String>,
    cacheGroupIds: List<String>,
    attemptsLeft: Int = PRUNE_ATTEMPTS,
  ) {
    var removed = false
    for (groupId in groupIds) {
      val group = actionManager.getAction(groupId) as? ActionGroup ?: continue
      removed = pruneGroup(group, actionManager, hiddenIds) || removed
    }
    if (removed) {
      // The children of a customised group are cached, so the bars have to build them again.
      for (groupId in cacheGroupIds + groupIds) {
        CustomActionsSchema.getInstance().invalidateCustomizedActionGroup(groupId)
      }
      CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
    }
    if (attemptsLeft <= 1) {
      return
    }
    // Run again after the frame is shown, when the toolbar holds its children. The delay is real: a burst of
    // `invokeLater` calls would finish before the toolbar is built.
    com.intellij.util.Alarm(Alarm.ThreadToUse.SWING_THREAD, null).addRequest(Runnable {
      pruneAll(actionManager, hiddenIds, groupIds, cacheGroupIds, attemptsLeft - 1)
    }, PRUNE_DELAY_MILLIS)
  }

  /**
   * Removes every child of [group] whose id is in [hiddenIds], and walks into the children that stay.
   *
   * A group holds either the action itself or a stub, and `DefaultActionGroup.remove` matches both. The walk goes into a
   * child before deciding, so a target that sits deeper than one level is reached too: `Repair IDE` sits beside the File
   * menu in the main menu group, and `Next Project Window` sits in the `OpenProjectWindows` group inside the Window
   * menu.
   *
   * @return true when at least one child left the tree.
   */
  private fun pruneGroup(group: ActionGroup, actionManager: ActionManager, hiddenIds: Set<String>): Boolean {
    val defaultGroup = group as? DefaultActionGroup ?: return false
    var removed = false
    // `getChildActionsOrStubs` is the untrusted list: it still holds the stubs, so an id lookup cannot miss a child that
    // the platform has not resolved yet.
    for (child in defaultGroup.getChildActionsOrStubs().toList()) {
      val id = if (child is ActionStubBase) child.id else actionManager.getId(child)
      if (id != null && id in hiddenIds) {
        defaultGroup.remove(child, actionManager)
        removed = true
        continue
      }
      if (child is ActionGroup) {
        removed = pruneGroup(child, actionManager, hiddenIds) || removed
      }
    }
    return removed
  }

  /**
   * Reports what the customisation record did, for the log.
   *
   * The check reads `getDefaultChildrenOrStubs()` on the customised group. That method applies the records without
   * running the update of any child, so it is safe on the startup thread, and it is the exact list the toolbar draws.
   * A `stillDrawn=true` means the record did not match.
   */
  private fun logToolbarGroups(actionManager: ActionManager) {
    val schema = CustomActionsSchema.getInstance()
    for ((groupId, groupLabel, actionId) in HIDDEN_TOOLBAR_BUTTONS) {
      val records = schema.getActions().count { url ->
        url.actionType == ActionUrl.DELETED && url.componentId == actionId && url.groupPath.lastOrNull() == groupLabel
      }
      val corrected = schema.getCorrectedAction(groupId, groupLabel) as? CustomisedActionGroup
      val stillDrawn = corrected?.getDefaultChildrenOrStubs()?.any { child ->
        (if (child is ActionStubBase) child.id else actionManager.getId(child)) == actionId
      }
      LOG.info("PandaGit toolbar '$groupId': records=$records, stillDrawn=$stillDrawn, registered=${actionManager.getAction(actionId) != null}")
    }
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

  /**
   * Removes the welcome screen entries that a Git client does not use.
   *
   * The welcome screen offers a "New Project" wizard and a "Learn" tab of tutorials. PandaGit opens one repository at a
   * time, and its empty screen greets the user instead of teaching the editor. Both are extension points, so the
   * registration goes rather than the button: the tab is created from a factory, and the wizard button is a group that a
   * customization module adds.
   */
  private fun hideWelcomeScreenEntries() {
    // The tab is unregistered by its class, which avoids building the tab only to throw it away.
    val factoryPoint =
      com.intellij.openapi.extensions.ExtensionPointName<com.intellij.openapi.wm.WelcomeTabFactory>(
        "com.intellij.welcomeTabFactory",
      ).point
    val learnFactory = factoryPoint.extensionList.firstOrNull { it.javaClass.name == LEARN_TAB_FACTORY_CLASS }
    if (learnFactory != null) {
      factoryPoint.unregisterExtension(learnFactory.javaClass)
      LOG.info("PandaGit removed the Learn tab of the welcome screen")
    }
    // The "New Project" button is the group `WelcomeScreen.DefaultNewProjectActionGroup`. Its registration is what the
    // quick start strip reads, so replacing the group leaves the strip with Open and Clone only.
    val actionManager = ActionManager.getInstance()
    for (actionId in WELCOME_SCREEN_REMOVED_ACTION_IDS) {
      val existing = actionManager.getAction(actionId)
      if (existing == null) {
        continue
      }
      if (existing is ActionGroup) {
        actionManager.replaceAction(actionId, EmptyActionGroup())
      }
      else {
        actionManager.replaceAction(actionId, EmptyAction())
      }
    }
    for (groupId in WELCOME_SCREEN_GROUP_IDS) {
      CustomActionsSchema.getInstance().invalidateCustomizedActionGroup(groupId)
    }
    CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
  }

  /**
   * Removes the copy button that sits beside the product name on the welcome screen.
   *
   * The button copies the build information to the clipboard, and the About dialog already has "Copy and Close". On a
   * Git client the logo strip is small, and a second copy action beside the name reads as a second way to do a thing
   * the About dialog already offers.
   *
   * The button is created inside `WelcomeScreenComponentFactory.createSmallLogo`, so it is removed from the panel after
   * the welcome frame is built. A `ComponentListener` waits for the frame to appear, because the panel does not exist
   * when this listener runs.
   */
  private fun removeWelcomeCopyButton() {
    val frame = com.intellij.openapi.wm.WindowManager.getInstance().findVisibleFrame() ?: return
    frame.addComponentListener(object : java.awt.event.ComponentAdapter() {
      override fun componentShown(e: java.awt.event.ComponentEvent?) {
        removeCopyButtonsFrom(frame)
        frame.removeComponentListener(this)
      }
    })
    // The frame can already be showing when this runs.
    removeCopyButtonsFrom(frame)
  }

  /** Walks the welcome frame and takes out the copy button of the logo strip. */
  private fun removeCopyButtonsFrom(container: java.awt.Container) {
    for (component in container.components) {
      // The button is an `ActionLink` of width 16 that holds a copy icon. Its own tooltip names the action it runs.
      if (component is com.intellij.ui.components.ActionLink) {
        // The tooltip is the localized text of `welcome.screen.copy.about.action.text`, so it is read from the bundle.
        val expected = com.intellij.ide.IdeBundle.message("welcome.screen.copy.about.action.text")
        if (component.toolTipText == expected) {
          val parent = component.parent
          if (parent is javax.swing.JComponent) {
            parent.remove(component)
            parent.revalidate()
            parent.repaint()
          }
          continue
        }
      }
      if (component is java.awt.Container) {
        removeCopyButtonsFrom(component)
      }
    }
  }

  private fun removeMainMenuGroups(actionManager: ActionManager) {
    val mainMenu = actionManager.getAction(MAIN_MENU_ID) as? DefaultActionGroup ?: return
    for (groupId in REMOVED_MENU_IDS) {
      val group = actionManager.getActionOrStub(groupId) ?: continue
      mainMenu.remove(group, actionManager)
    }
  }

  /**
   * Removes the editor commands from the Project view context menu.
   *
   * PandaGit shows a file tree beside a diff and a commit list. The Project view popup still offers the commands of a
   * full IDE: a usage search, a text replacement across the tree, an inspection run, a code reformat, an import
   * optimisation, a cache repair, and the root marks of a build model. None of them has a result in a repository this
   * product only reads.
   *
   * Three kinds of entry need three kinds of handling. A plain action is removed from its parent group. A group that
   * builds its children on every update, or that carries a shortcut a user can still press, has its registration
   * replaced. The "New" submenu keeps only two rows, so its whole child list is replaced.
   */
  private fun hideProjectViewActions(actionManager: ActionManager) {
    var changed = false
    for (groupId in PROJECT_VIEW_MENU_IDS) {
      val group = actionManager.getAction(groupId) as? ActionGroup ?: continue
      changed = pruneGroup(group, actionManager, HIDDEN_PROJECT_VIEW_ACTION_IDS) || changed
    }
    // A group is replaced by `EmptyActionGroup`, not by `EmptyAction`: the manager refuses to swap a group for a plain
    // action and logs an error instead, which is why the entry stayed in the menu.
    for (actionId in HIDDEN_PROJECT_VIEW_GROUP_IDS) {
      val existing = actionManager.getAction(actionId)
      if (existing == null || existing is EmptyActionGroup) {
        continue
      }
      actionManager.replaceAction(actionId, EmptyActionGroup())
      changed = true
    }
    // `ReplaceInPath` and `NewScratchFile` are replaced rather than removed from the group. A shortcut is registered
    // against the action, not the menu row, so a removed row would leave the dialog one keystroke away. The replacement
    // takes both: the row draws nothing, and the shortcut resolves to an action that does nothing.
    for (actionId in REPLACED_PROJECT_VIEW_ACTION_IDS) {
      val existing = actionManager.getAction(actionId)
      if (existing == null || existing is EmptyAction) {
        continue
      }
      actionManager.replaceAction(actionId, EmptyAction())
      changed = true
    }
    if (!changed) {
      return
    }
    // A customised group caches the children it built, so the popup would keep drawing the old rows.
    for (groupId in PROJECT_VIEW_MENU_IDS + PROJECT_VIEW_PARENT_GROUP_IDS + NEW_MENU_PARENT_GROUP_IDS) {
      CustomActionsSchema.getInstance().invalidateCustomizedActionGroup(groupId)
    }
    CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
  }

  /**
   * Removes the button that opens another log in an editor tab.
   *
   * The log of this product is a pinned tab that the user cannot close, and a second tab of the same history would
   * repeat the branch tree beside it. The button sits in `Vcs.Log.Toolbar.Internal`, a group the log toolbar reads on
   * every update.
   */
  private fun hideLogToolbarButtons(actionManager: ActionManager) {
    var changed = false
    for (groupId in LOG_TOOLBAR_GROUP_IDS) {
      val group = actionManager.getAction(groupId) as? ActionGroup ?: continue
      changed = pruneGroup(group, actionManager, HIDDEN_LOG_TOOLBAR_ACTION_IDS) || changed
    }
    if (!changed) {
      return
    }
    for (groupId in LOG_TOOLBAR_GROUP_IDS) {
      CustomActionsSchema.getInstance().invalidateCustomizedActionGroup(groupId)
    }
    CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
  }

  /**
   * Leaves only "File" and "Directory" in the "New" submenu.
   *
   * The submenu collects every file type the IDE can create, and a plugin that registers a template adds another row.
   * A Git client creates no source file, so the list reads as a menu of things that do not belong to it.
   *
   * The group is rebuilt instead of walked, because the rows arrive from three sources at once: a static XML list, a
   * template registry, and plugins that add their own row. The rebuild runs late, after the plugins have registered.
   */
  private fun keepOnlyFileAndDirectoryInNewMenu(actionManager: ActionManager) {
    val group = actionManager.getAction(NEW_MENU_ID) as? DefaultActionGroup ?: return
    val kept = NEW_MENU_KEPT_ACTION_IDS.mapNotNull { actionManager.getAction(it) }
    if (group.getChildActionsOrStubs().size == kept.size && group.getChildActionsOrStubs().contentEquals(kept.toTypedArray())) {
      return
    }
    group.removeAll()
    for (action in kept) {
      group.add(action)
    }
    for (actionId in NEW_MENU_REPLACED_ACTION_IDS) {
      val existing = actionManager.getAction(actionId)
      if (existing == null || existing is EmptyAction) {
        continue
      }
      actionManager.replaceAction(actionId, EmptyAction())
    }
    // The "New" submenu is reached through the weighing wrapper, which builds its children itself.
    for (groupId in NEW_MENU_PARENT_GROUP_IDS + PROJECT_VIEW_MENU_IDS) {
      CustomActionsSchema.getInstance().invalidateCustomizedActionGroup(groupId)
    }
    CustomActionsSchema.getInstance().setCustomizationSchemaForCurrentProjects()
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
    val LOG: Logger = Logger.getInstance("com.pandagit.PandaGitMenuListener")

    const val MAIN_MENU_ID = "MainMenu"

    /** The name the customisation schema gives the root of every record. */
    const val ROOT_GROUP_NAME = "root"

    /**
     * How many times the prune repeats.
     *
     * The toolbar of the window is built when the frame is shown, and a plugin registers its actions while it loads.
     * Both can come after the frame creation event, so the walk repeats, and a repeated walk finds nothing once the tree
     * is clean.
     */
    const val PRUNE_ATTEMPTS: Int = 12

    /** How long to wait between two walks of the bars. */
    const val PRUNE_DELAY_MILLIS: Int = 500

    /** How long to wait before the single late pass that covers a late plugin load. */
    const val REFRESH_DELAY_MILLIS: Int = 3_000

    /**
     * How many times the log toolbar is walked after the window is up.
     *
     * The log frame is built when the log tab opens, and the tab restores at a different moment on each start. A walk
     * that runs before the frame reaches a group the log has not read, so the walk repeats for a short while.
     */
    const val LOG_TOOLBAR_PRUNE_ATTEMPTS: Int = 8

    /** A position past the end of any toolbar, so a place-based match removes nothing. */
    const val UNKNOWN_POSITION: Int = 10_000

    /** The id of the action that opens the Find in Files panel. */
    const val FIND_IN_FILES_ACTION_ID = "FindInPath"

    /** The class of the factory that builds the Learn tab of the classic welcome screen. */
    const val LEARN_TAB_FACTORY_CLASS = "com.intellij.openapi.wm.impl.welcomeScreen.LearnIdeTabFactory"

    /**
     * The welcome screen entries that PandaGit does not show.
     *
     * `WelcomeScreen.DefaultNewProjectActionGroup` is the toolbar button, and `WelcomeScreen.DefaultNewProjectAction` is
     * the tile of the empty state. Both open a wizard that builds a project from a template of a full IDE.
     */
    val WELCOME_SCREEN_REMOVED_ACTION_IDS: List<String> = listOf(
      "WelcomeScreen.DefaultNewProjectActionGroup",
      "WelcomeScreen.DefaultNewProjectAction",
    )

    /** The groups that cache the quick start strip of the welcome screen. */
    val WELCOME_SCREEN_GROUP_IDS: List<String> = listOf(
      "WelcomeScreen.QuickStart",
      "WelcomeScreen.QuickStart.EmptyState",
      "WelcomeScreen.QuickStart.ProjectsState",
    )

    /**
     * The menu entries that PandaGit does not show.
     *
     * The File entries describe work on settings, templates, print and the local history of an editor. The View entries
     * look a symbol up or list the recent files of an editing session. A Git client does none of it.
     *
     * `NewElementInMenuGroup` is the id of the "New" submenu. The platform registers it under that name, and the File
     * menu refers to it from `OpenProjectGroup`, not by a `New` id.
     */
    val HIDDEN_MENU_ACTION_IDS: Set<String> = setOf(
      // File
      "NewElementInMenuGroup",
      "RecentProjectListGroup",
      "\$LRU",
      "FilePropertiesGroup",
      "LocalHistory",
      "SaveAll",
      "CallSaul",
      "FileOtherSettingsGroup",
      "SaveFileAsTemplate",
      "FileExportGroup",
      "Print",
      // View
      "QuickActions",
      "RecentLocations",
      "RecentFiles",
      "RecentFilesFallback",
      "RecentChangedFiles",
      "RecentChangedFilesFallback",
      "QuickChangeScheme",
      "EditorBidiTextDirection",
      // Git
      "Vcs.Show.Log",
      // Window
      "NextProjectWindow",
      "PreviousProjectWindow",
      // Help
      "GotoAction",
      "HelpTopics",
      "WhatsNewAction",
      "OnlineDocAction",
      "Help.JetBrainsTV",
      "Help.KeymapReference",
      "ReportProblem",
      "SendFeedback",
      // The toolbar widget menu, opened by the three dots at the right of the window title.
      "RunAnything",
      "ChangeKeymap",
      // The toggle that brings back the toolbar of the old UI.
      "ViewObsoleteToolbarAction",
      // The hammer that the Atom Material Icons plugin adds to the toolbar. This product keeps the icons of the plugin of
      // a previous build and drops the settings of the plugin, so the button has nothing to open. The atom button stays:
      // it holds the settings a user may still want.
      "AtomFileIcons.OldToolbar",
    )

    /**
     * The toolbar buttons that PandaGit hides, as (group id, group label, action id).
     *
     * The label is the name the customisation schema gave the group: `Right` for `MainToolbarRight`. The schema matches
     * a record by that label, so the id alone is not enough.
     *
     * The hammer of the Atom Material Icons plugin is hidden here. The plugin adds the same group to the old toolbar and
     * to the right side of the new one, so both are listed. The atom button of the plugin stays: it holds the settings a
     * user may still want.
     */
    val HIDDEN_TOOLBAR_BUTTONS: List<Triple<String, String, String>> = listOf(
      Triple("MainToolbarRight", "Right", "AtomFileIcons.OldToolbar"),
    )

    /**
     * The entries of the Project view context menu that PandaGit does not show.
     *
     * `FindUsages` searches a symbol table, `InspectCode` runs an inspection, `ReformatCode` and `OptimizeImports`
     * restyle source that this product never edits, and `MarkRootGroup` sets the root marks of a build model. A Git
     * client reads a diff, so none of them has a result. `ReplaceInPath` is handled beside this list, because its
     * shortcut goes with it.
     *
     * `ProjectViewPopupMenuModifyGroup` holds three of the ids, and the popup reaches them one level down, so the walk
     * goes into the submenu.
     */
    val HIDDEN_PROJECT_VIEW_ACTION_IDS: Set<String> = setOf(
      "FindUsages",
      "InspectCode",
      "ReformatCode",
      "OptimizeImports",
      "MarkRootGroup",
      // "Associate with File Type..." sits at the top of the popup, beside "New".
      "AssociateWithFileType",
      // "Override File Type" sits in `MarkFileAs`, which the popup reaches through the modify group.
      "OverrideFileTypeAction",
      "ReverteOverrideFileTypeAction",
    )

    /**
     * The "New" submenu, which keeps only the two rows of a file tree.
     *
     * `NewFile` opens an empty file and `NewDir` opens a directory. Every other row creates a kind of source file that a
     * Git client never writes, so the two stay and the rest go.
     */
    const val NEW_MENU_ID = "NewGroup"

    /** The rows of the "New" submenu that stay. */
    val NEW_MENU_KEPT_ACTION_IDS: List<String> = listOf(
      "NewFile",
      "NewDir",
    )

    /**
     * The "New" rows whose shortcut goes with them.
     *
     * `NewScratchFile` is the only row with a shortcut of its own: `Ctrl+Alt+Shift+Insert`. The row leaves with the
     * rebuild above, and the replacement makes the shortcut reach nothing.
     */
    val NEW_MENU_REPLACED_ACTION_IDS: List<String> = listOf(
      "NewScratchFile",
    )

    /**
     * The groups that hold a cached copy of the "New" submenu.
     *
     * `WeighingNewGroup` is the wrapper the popup actually shows. It reads the children of `NewGroup` on every update,
     * so it has to drop its cache when that list changes.
     */
    val NEW_MENU_PARENT_GROUP_IDS: List<String> = listOf(
      "WeighingNewGroup",
    )

    /**
     * The Project view entries that are groups with built children.
     *
     * `CacheRecovery` draws `Repair IDE on File` from its own `getChildren`, so the child it returns is new on every
     * update and a walk cannot remove it. The registration is replaced instead, and the whole entry leaves the menu.
     */
    val HIDDEN_PROJECT_VIEW_GROUP_IDS: List<String> = listOf(
      "CacheRecovery",
    )

    /**
     * The log toolbar entries that PandaGit does not show.
     *
     * `Vcs.Log.OpenAnotherTabInEditor` draws the "Open New Git Log Editor Tab" button. The log of this product is a
     * pinned tab, and a second tab of the same history repeats the branch tree beside it.
     */
    val HIDDEN_LOG_TOOLBAR_ACTION_IDS: Set<String> = setOf(
      "Vcs.Log.OpenAnotherTabInEditor",
    )

    /**
     * The log groups the toolbar walk covers.
     *
     * `Vcs.Log.Toolbar.Internal` holds the button, and `Vcs.Log.Toolbar.RightCorner` is the strip that the log window
     * builds its controls from.
     */
    val LOG_TOOLBAR_GROUP_IDS: List<String> = listOf(
      "Vcs.Log.Toolbar.Internal",
      "Vcs.Log.Toolbar.RightCorner",
      "Vcs.Log.Toolbar",
    )

    /**
     * The groups the Project view walk covers.
     *
     * `ProjectViewPopupMenu` holds the plain actions and the "Cache Recovery" entry, and
     * `ProjectViewPopupMenuModifyGroup` holds Reformat, Optimize Imports and Delete. `ProjectViewPopupMenuSettingsGroup`
     * holds `MarkRootGroup`.
     */
    val PROJECT_VIEW_MENU_IDS: List<String> = listOf(
      "ProjectViewPopupMenu",
      "ProjectViewPopupMenuModifyGroup",
      "ProjectViewPopupMenuSettingsGroup",
    )

    /**
     * The groups that hold a cached copy of the Project view popup.
     *
     * `ScopeViewPopupMenu` refers to `ProjectViewPopupMenu`, and the navigation bar builds from the same source. Each
     * wrapper keeps the children it built, so all of them drop that cache when a row is removed.
     */
    val PROJECT_VIEW_PARENT_GROUP_IDS: List<String> = listOf(
      "ScopeViewPopupMenu",
      "NavbarPopupMenu",
    )

    /**
     * The actions whose row goes, and whose shortcut goes with it.
     *
     * Only `ReplaceInPath` is listed. Its `Ctrl+Shift+R` is bound to the action itself, so a removed row would leave
     * the replace dialog one keystroke away. The registration is replaced, which takes both the row and the shortcut.
     */
    val REPLACED_PROJECT_VIEW_ACTION_IDS: List<String> = listOf(
      "ReplaceInPath",
    )

    /**
     * The menus whose children the prune walks.
     *
     * `MainMenu` itself is walked as well: the platform adds `Repair IDE` to the File menu through the main menu group
     * rather than the File group, so the walk has to reach both.
     */
    val PRUNED_MENU_IDS: List<String> = listOf(
      "MainMenu",
      "FileMenu",
      "ViewMenu",
      "Git.Menu",
      "WindowMenu",
      "HelpMenu",
      // The popup of the three dots follows the same walk: Run Anything and Keymap sit there, beside Settings and
      // Plugins, and a Git client offers neither.
      "SettingsEntryPointGroup",
      "UIToggleActions",
      // The plugin adds the hammer to the toolbar through `add-to-group`, which puts the action itself in the group and
      // leaves no stub behind. A replacement by id cannot reach that instance, so the toolbars are walked as well.
      "MainToolBar",
      "MainToolbarLeft",
      "MainToolbarCenter",
      "MainToolbarRight",
    )

    /**
     * The groups whose cached children hold the hidden entries.
     *
     * `FileOpenGroup` holds "New" and "Recent Projects", and `ViewMenu` holds the rest. Their customised wrappers keep
     * the children they built, so those wrappers are the handles to drop that cache.
     */
    val HIDDEN_MENU_PARENT_GROUP_IDS = listOf(
      "FileOpenGroup",
      "FileMenu",
      "ViewMenu",
      "MainMenu",
    )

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
