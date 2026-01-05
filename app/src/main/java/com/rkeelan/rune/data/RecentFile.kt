package com.rkeelan.rune.data

import kotlinx.serialization.Serializable

@Serializable
data class RecentFile(
    val uriString: String,
    val name: String,
    val lastOpened: Long = System.currentTimeMillis()
)
