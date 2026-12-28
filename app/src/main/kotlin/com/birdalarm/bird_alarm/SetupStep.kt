package com.birdalarm.bird_alarm

internal const val SETUP_KEY = "setup_step"
internal enum class SetupStep { Permissions, Key, Choice, Location, Catalog, Done }

internal fun initialStep(saved: String?, existingInstall: Boolean): SetupStep =
    SetupStep.entries.firstOrNull { it.name == saved }
        ?: if (existingInstall) SetupStep.Done else SetupStep.Permissions
