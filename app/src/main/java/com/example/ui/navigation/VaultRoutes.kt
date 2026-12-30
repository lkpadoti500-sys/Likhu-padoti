package com.example.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
data object RouteVaultHome

@Serializable
data object RouteMediaImport

@Serializable
data class RouteMediaViewer(
    val initialMediaId: Long,
    val mediaTypeName: String,
    val sortOptionName: String
)
