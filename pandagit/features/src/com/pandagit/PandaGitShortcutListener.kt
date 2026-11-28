// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.keymap.KeymapManager

/**
 * Removes the shortcuts that open the search popup.
 *
 * The Search Everywhere popup searches every file, symbol, and action of a project. PandaGit opens a Git repository to
 * read a diff and a history, so the popup finds nothing that the user acts on, and its shortcuts take keystrokes that
 * belong to nothing else.
 *
 * The listener runs once, when the frame exists, which is after the keymap is loaded.
 */
internal class PandaGitShortcutListener : AppLifecycleListener {
  override fun appFrameCreated(commandLineArgs: List<String>) {
    val keymap = KeymapManager.getInstance().activeKeymap
    for (actionId in SEARCH_ACTION_IDS) {
      for (shortcut in keymap.getShortcuts(actionId)) {
        keymap.removeShortcut(actionId, shortcut)
      }
    }
    // Find in Files is an empty action now, but its shortcut would still reach the empty action and do nothing visible.
    // Removing the shortcut keeps Ctrl+Shift+F from doing anything at all.
    for (actionId in EMPTIED_ACTION_IDS) {
      for (shortcut in keymap.getShortcuts(actionId)) {
        keymap.removeShortcut(actionId, shortcut)
      }
    }
  }

  private companion object {
    /** The ids of the actions that hold a shortcut without a menu entry to reach. */
    val EMPTIED_ACTION_IDS = listOf(
      "FindInPath",
      // Find Action opens the popup that lists every action of the IDE. The Help menu entry is gone, and the popup only
      // offers commands that a Git client never runs, so Ctrl+Shift+A must not open it either.
      "GotoAction",
    )

    /**
     * The actions that open the search popup.
     *
     * `SearchEverywhere` answers the double Shift gesture and the Ctrl+Shift+N and Ctrl+Shift+F keys, so one entry
     * covers every shortcut that the default keymap gives it. The toolbar entry is a separate action, which is why it
     * appears here too.
     */
    val SEARCH_ACTION_IDS = listOf(
      "SearchEverywhere",
      "SearchEverywhereNewToolbarAction",
    )
  }
}
