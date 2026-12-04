package com.kylon.assistant.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.kylon.assistant.data.local.entity.MemoryEntity
import com.kylon.assistant.data.local.entity.PlaceEntity
import com.kylon.assistant.data.local.entity.RoutineEntity

@Database(
    entities = [
        PlaceEntity::class,
        RoutineEntity::class,
        MemoryEntity::class
    ],
    version = 1,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class KylonDatabase : RoomDatabase() {

    abstract fun kylonDao(): KylonDao

    companion object {
        private const val DB_NAME = "kylon.db"

        @Volatile
        private var instance: KylonDatabase? = null

        fun getInstance(context: Context): KylonDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    KylonDatabase::class.java,
                    DB_NAME
                ).build().also { instance = it }
            }
    }
}