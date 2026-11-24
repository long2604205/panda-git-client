// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.DynamicBundle

/**
 * The messages of the Repository tool window.
 *
 * The PandaGit features module belongs to the product's core plugin, and a core plugin descriptor cannot declare a
 * resource bundle. A bundle that names its own class works the same way and needs no descriptor entry.
 */
internal object PandaGitRepositoryBundle : DynamicBundle(PandaGitRepositoryBundle::class.java, "messages.PandaGitBundle") {
  fun message(key: String, vararg params: Any?): String = getMessage(key, *params)
}
