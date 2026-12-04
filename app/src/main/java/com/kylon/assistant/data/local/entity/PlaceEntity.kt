package com.kylon.assistant.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "places")
data class PlaceEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val name: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
    val aliases: List<String> = emptyList(),
    @ColumnInfo(name = "is_favorite_route_target")
    val isFavoriteRouteTarget: Boolean = false
)