// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.ide.util.PropertiesComponent

/**
 * Keeps the order in which a project joined the recent project list.
 *
 * The platform list is ordered by the last activation, not by insertion: `RecentProjectsManagerBase.markPathRecent`
 * removes a path and puts it back at the end, and `getRecentPaths` reverses the map. Opening a project therefore moves
 * it to the front of that list.
 *
 * The Repository tab keeps its own order instead. A path takes a place the first time PandaGit sees it, and it keeps
 * that place until the user removes the path from the recent list. Opening a project does not move it.
 */
internal object PandaGitRepositoryOrder {
  /**
   * The property that holds the paths in display order.
   *
   * It belongs to the application, not to a project, because the recent project list spans every project.
   */
  private const val ORDER_KEY: String = "pandagit.repository.order"

  /**
   * Returns [items] in the order that they joined the recent project list.
   *
   * A path that the stored order does not name yet is added at the end. [items] arrives newest first, so the tail is
   * reversed before it is appended: the last path of the tail joined the list first.
   */
  fun sort(items: List<PandaGitRepositoryItem>): List<PandaGitRepositoryItem> {
    if (items.size < 2) {
      return items
    }

    val properties = PropertiesComponent.getInstance()
    val stored = properties.getList(ORDER_KEY).orEmpty()
    val presentPaths = items.mapTo(HashSet(items.size)) { it.path }

    // A path that the user removed from the recent list leaves the stored order with it.
    val kept = stored.filter { it in presentPaths }
    val keptPaths = kept.toHashSet()
    val added = items.asReversed().map { it.path }.filter { it !in keptPaths }
    val order = kept + added

    if (order != stored) {
      properties.setList(ORDER_KEY, order)
    }

    val rank = HashMap<String, Int>(order.size)
    for ((index, path) in order.withIndex()) {
      rank.put(path, index)
    }
    return items.sortedBy { rank[it.path] ?: Int.MAX_VALUE }
  }
}
