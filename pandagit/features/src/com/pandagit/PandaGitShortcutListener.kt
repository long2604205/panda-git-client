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
    for (shortcut in keymap.getShortcuts(FIND_IN_FILES_ACTION_ID)) {
      keymap.removeShortcut(FIND_IN_FILES_ACTION_ID, shortcut)
    }
  }

  private companion object {
    /** The id of the action that opens the Find in Files panel. */
    const val FIND_IN_FILES_ACTION_ID = "FindInPath"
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
