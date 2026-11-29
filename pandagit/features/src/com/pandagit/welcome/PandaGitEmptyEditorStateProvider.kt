// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.welcome

import com.intellij.openapi.fileEditor.impl.EditorEmptyStateComponentProvider
import com.intellij.openapi.fileEditor.impl.EditorsSplitters
import com.intellij.openapi.fileEditor.impl.buildEditorEmptyStateComponentOnUiThread
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Shows a greeting in the empty editor area.
 *
 * A project opens before the first file does, so the editor area is empty. The platform paints a list of editing
 * shortcuts there, and `PandaGitMenuListener` turns that painter off because none of the shortcuts names a feature this
 * product shows. With the painter off, the platform fallback reports itself unavailable, and this provider is the only
 * empty state left.
 *
 * The greeting is text only. The area belongs to the user until a file opens in it, so the panel claims no focus and
 * answers no click.
 */
internal class PandaGitEmptyEditorStateProvider : EditorEmptyStateComponentProvider {
  override fun getKind(): EditorEmptyStateComponentProvider.Kind =
    EditorEmptyStateComponentProvider.Kind.FALLBACK

  override fun isAvailable(splitters: EditorsSplitters): Boolean = true

  override suspend fun createComponent(splitters: EditorsSplitters): JComponent {
    return buildEditorEmptyStateComponentOnUiThread {
      PandaGitGreetingPanel()
    }
  }
}

/** The centred greeting. */
private class PandaGitGreetingPanel : JPanel(BorderLayout()) {
  init {
    isOpaque = false
    isFocusable = false
    add(
      JLabel(TEXT, SwingConstants.CENTER).apply {
        font = JBUI.Fonts.label(GREETING_FONT_SIZE).deriveFont(Font.PLAIN)
        foreground = JBColor.foreground()
      },
      BorderLayout.CENTER,
    )
  }

  private companion object {
    const val TEXT: String = "Welcome to PandaGit"
    const val GREETING_FONT_SIZE: Float = 20f
  }
}
