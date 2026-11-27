// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.branch

import com.intellij.DynamicBundle

/** The messages of the Branch tool window. */
internal object PandaGitBranchBundle : DynamicBundle(PandaGitBranchBundle::class.java, "messages.PandaGitBranchBundle") {
  fun message(key: String, vararg params: Any?): String = getMessage(key, *params)
}
