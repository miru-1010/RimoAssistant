package com.kylon.assistant.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "routines",
    foreignKeys = [
        ForeignKey(
            entity = PlaceEntity::class,
            parentColumns = ["id"],
            childColumns = ["place_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [Index(value = ["place_id"])]
)
data class RoutineEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val title: String,
    /** RFC 5545 RRULE 문자열. 예: "FREQ=WEEKLY;BYDAY=MO,WE" */
    val rrule: String,
    /** "HH:mm" 24시간 형식 */
    @ColumnInfo(name = "time_string")
    val timeString: String,
    @ColumnInfo(name = "place_id")
    val placeId: Long? = null,
    val supplies: String? = null,
    @ColumnInfo(name = "pre_alert_minutes")
    val preAlertMinutes: Int = 30,
    /** 1회성 건너뛰기 날짜 목록. "yyyy-MM-dd" 형식 */
    @ColumnInfo(name = "skipped_dates")
    val skippedDates: List<String> = emptyList()
)