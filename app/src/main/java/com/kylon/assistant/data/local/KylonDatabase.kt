package com.kylon.assistant.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.kylon.assistant.data.local.entity.ContactEntity
import com.kylon.assistant.data.local.entity.MemoryEntity
import com.kylon.assistant.data.local.entity.PlaceEntity
import com.kylon.assistant.data.local.entity.RoutineEntity

@Database(
    entities = [
        PlaceEntity::class,
        RoutineEntity::class,
        MemoryEntity::class,
        ContactEntity::class
    ],
    version = 2,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class KylonDatabase : RoomDatabase() {

    abstract fun kylonDao(): KylonDao
    abstract fun contactDao(): ContactDao

    companion object {
        private const val DB_NAME = "kylon.db"

        @Volatile
        private var instance: KylonDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `contacts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `phone` TEXT NOT NULL, `aliases` TEXT NOT NULL)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_contacts_name` ON `contacts` (`name`)")
            }
        }

        fun getInstance(context: Context): KylonDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    KylonDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
    }
}