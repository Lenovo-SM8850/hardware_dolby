/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.tile

import android.content.res.Resources
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.lunaris.dolby.R
import org.lunaris.dolby.data.DolbyRepository

class DolbyTileService : TileService() {

    private val scope = CoroutineScope(Dispatchers.Main)
    private var listeningJob: Job? = null
    private var repository: DolbyRepository? = null

    private fun getRepository(): DolbyRepository {
        return repository ?: DolbyRepository(applicationContext).also { repository = it }
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
        listeningJob?.cancel()
        listeningJob = scope.launch {
            val repo = getRepository()
            combine(repo.enabled, repo.currentProfile) { enabled, profile ->
                enabled to profile
            }.collect { updateTile() }
        }
    }

    override fun onStopListening() {
        listeningJob?.cancel()
        listeningJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val repo = getRepository()
        val enabled = repo.getDolbyEnabled()
        repo.setDolbyEnabled(!enabled)
        updateTile()
    }

    override fun onDestroy() {
        scope.cancel()
        repository?.close()
        repository = null
        super.onDestroy()
    }

    private fun updateTile() {
        qsTile?.apply {
            val repo = getRepository()
            val enabled = repo.getDolbyEnabled()
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = getProfileName(repo)
            updateTile()
        }
    }

    private fun getProfileName(repo: DolbyRepository): String {
        val profile = repo.getCurrentProfile()
        val profiles = resources.getStringArray(R.array.dolby_profile_entries)
        val profileValues = resources.getStringArray(R.array.dolby_profile_values)
        
        return try {
            val index = profileValues.indexOf(profile.toString())
            if (index != -1) profiles[index] else getString(R.string.dolby_unknown)
        } catch (e: Exception) {
            getString(R.string.dolby_unknown)
        }
    }
}
