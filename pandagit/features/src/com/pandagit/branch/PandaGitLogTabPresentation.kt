// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.icons.AllIcons
import com.intellij.ide.FileIconProvider
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcs.log.ui.editor.VcsLogFile
import javax.swing.Icon

/** The fixed name of the log tab. */
internal const val LOG_TAB_TITLE: String = "Git Logs"

/** The icon of the log tab, which is the icon of the Branch tool window. */
internal val LOG_TAB_ICON: Icon
  get() = AllIcons.Vcs.Branch

/**
 * Gives the log tab its fixed name.
 *
 * The platform names a log tab after the branches that its filter selects, so the name would change on every branch
 * click. This provider answers first, because the platform takes the first provider that returns a name, and the Git
 * plugin's provider would otherwise win and restore the moving name.
 */
internal class PandaGitLogTabTitleProvider : EditorTabTitleProvider, DumbAware {
  override fun getEditorTabTitle(project: Project, file: VirtualFile): String? {
    return if (file is VcsLogFile) LOG_TAB_TITLE else null
  }

  override fun getEditorTabTooltipHtml(project: Project, file: VirtualFile): HtmlChunk? {
    return if (file is VcsLogFile) HtmlChunk.text(LOG_TAB_TITLE) else null
  }
}

/**
 * Gives the log tab the icon of the Branch tool window.
 *
 * The two tabs show the two halves of the same Git history: the branches, and the commits of those branches. One icon
 * tells a user that they belong together. This provider answers first for the same reason as
 * [PandaGitLogTabTitleProvider]: the Git plugin's provider returns its own icon, and that icon would win otherwise.
 */
internal class PandaGitLogFileIconProvider : FileIconProvider {
  override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
    return if (file is VcsLogFile) LOG_TAB_ICON else null
  }
}
