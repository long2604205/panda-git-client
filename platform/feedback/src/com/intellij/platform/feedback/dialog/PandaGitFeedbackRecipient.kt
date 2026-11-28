// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.intellij.platform.feedback.dialog

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationInfo
import java.net.URLEncoder

/**
 * The address that receives the feedback of this build.
 *
 * The feedback dialog of the platform posts its answer to a form of JetBrains, and that form belongs to the JetBrains
 * products. PandaGit carries its own build number and its own name, so a report that reaches that form names a product
 * the support desk cannot place, and nothing comes back to the person who can fix it. The answer is therefore handed to
 * the mail program of the system, addressed to the maintainer of this build.
 *
 * A mail program is not guaranteed to exist. The caller falls back to the platform form when [open] answers false, so a
 * machine without a mail client still reports something.
 */
internal object PandaGitFeedbackRecipient {
  /** The address of the maintainer of this build. */
  private const val RECIPIENT: String = "zhilong2412@gmail.com"

  /**
   * Opens the mail program with the report filled in.
   *
   * @param report the text that the dialog collected, with the answers and the system information.
   * @return true when the mail program took the message; false when the system has no handler, and the caller should use
   * the platform form instead.
   */
  fun open(report: String): Boolean {
    val appInfo = ApplicationInfo.getInstance()
    val product = appInfo.fullApplicationName ?: appInfo.versionName
    val build = appInfo.build.asString()
    val subject = "$product feedback ($build)"
    val body = report + "\n\n---\nSent from $product $build"

    val uri = "mailto:$RECIPIENT?subject=${encode(subject)}&body=${encode(body)}"
    return runCatching {
      BrowserUtil.browse(uri)
    }.isSuccess
  }

  /** Percent-encodes a value for a `mailto` query, which RFC 6068 spells with UTF-8. */
  private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}
