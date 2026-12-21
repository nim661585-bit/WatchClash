package com.watchclash.app

import android.content.Context
import java.io.File

object ProfileManager {
    private const val DIR_NAME = "profiles"

    fun profilesDir(context: Context): File {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun list(context: Context): List<File> {
        return profilesDir(context)
            .listFiles { f -> f.isFile && (f.name.endsWith(".yaml") || f.name.endsWith(".yml")) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun current(context: Context): File? {
        val name = AppPrefs.currentProfile
        if (name.isNotEmpty()) {
            val f = File(profilesDir(context), name)
            if (f.exists()) return f
        }
        return list(context).firstOrNull()
    }

    fun save(context: Context, name: String, content: String): File {
        val safe = name.replace(Regex("[^A-Za-z0-9._\\-]"), "_").trim('_', '.')
        val fileName = when {
            safe.isEmpty() -> "profile_${System.currentTimeMillis()}.yaml"
            safe.endsWith(".yaml", true) || safe.endsWith(".yml", true) -> safe
            else -> "$safe.yaml"
        }
        val f = File(profilesDir(context), fileName)
        f.writeText(content)
        return f
    }

    fun setCurrent(name: String) {
        AppPrefs.currentProfile = name
    }

    fun delete(context: Context, name: String) {
        val f = File(profilesDir(context), name)
        if (f.exists()) f.delete()
        if (AppPrefs.currentProfile == name) AppPrefs.currentProfile = ""
    }

    fun displayName(f: File): String = f.nameWithoutExtension
}
