// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsRoot
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.log.VcsLogFilterCollection
import com.intellij.vcs.log.VcsLogProvider
import com.intellij.vcs.log.data.VcsLogData
import com.intellij.vcs.log.impl.CustomVcsLogUiFactoryProvider
import com.intellij.vcs.log.impl.MainVcsLogUiProperties
import com.intellij.vcs.log.impl.VcsLogManager
import com.intellij.vcs.log.impl.VcsLogManager.BaseVcsLogUiFactory
import com.intellij.vcs.log.ui.MainVcsLogUi
import com.intellij.vcs.log.ui.VcsLogColorManager
import com.intellij.vcs.log.ui.VcsLogUiImpl
import com.intellij.vcs.log.visible.VisiblePackRefresherImpl
import git4idea.GitVcs

/**
 * Builds the log of PandaGit without the branch panel.
 *
 * The Git plugin builds every log around a branch tree: the tree sits in a splitter beside the commit table, and a
 * narrow stripe opens and closes it. PandaGit shows the branches in its own Branch tool window, so that tree is a second
 * copy of the same list. The usual way to remove it is to switch the panel off after the log appears, but the tree and
 * its splitter are built first, and a user sees them for a moment on every project open.
 *
 * This provider answers before the Git one, so the log is a plain [VcsLogUiImpl] and the tree is never built. Nothing
 * is hidden later, because nothing exists to hide.
 *
 * The version control system is checked first. Another system can register its own log, and PandaGit must only replace
 * the log of a Git repository.
 */
internal class PandaGitLogUiFactoryProvider(private val project: Project) : CustomVcsLogUiFactoryProvider {
  override fun isActive(providers: Map<VirtualFile, VcsLogProvider>): Boolean {
    val gitRoots = ProjectLevelVcsManager.getInstance(project).allVcsRoots.asSequence()
      .filter { it.vcs?.keyInstanceMethod == GitVcs.getKey() }
      .map(VcsRoot::getPath)
      .toSet()
    // The same answer as the Git provider. PandaGit must replace that provider in every case where it answers, and a
    // narrower condition would let the branch panel through.
    return gitRoots.containsAll(providers.keys)
  }

  override fun createLogUiFactory(
    logId: String,
    vcsLogManager: VcsLogManager,
    filters: VcsLogFilterCollection?,
  ): VcsLogManager.VcsLogUiFactory<out MainVcsLogUi> =
    PandaGitLogUiFactory(vcsLogManager, logId, filters)
}

/**
 * Creates the plain log UI.
 *
 * The base factory builds the properties, the refresher and the filterer, and leaves only the UI class to the
 * subclass. A plain [VcsLogUiImpl] holds the filter row, the commit table and the details, and no branch panel.
 */
private class PandaGitLogUiFactory(
  logManager: VcsLogManager,
  logId: String,
  filters: VcsLogFilterCollection?,
) : BaseVcsLogUiFactory<VcsLogUiImpl>(logId, filters, logManager.uiProperties, logManager.colorManager) {
  override fun createVcsLogUiImpl(
    logId: String,
    logData: VcsLogData,
    properties: MainVcsLogUiProperties,
    colorManager: VcsLogColorManager,
    refresher: VisiblePackRefresherImpl,
    filters: VcsLogFilterCollection?,
  ) = VcsLogUiImpl(logId, logData, colorManager, properties, refresher, filters)
}
