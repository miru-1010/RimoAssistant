package com.kylon.assistant.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.kylon.assistant.data.local.entity.ContactEntity

@Dao
interface ContactDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(contact: ContactEntity): Long

    @Query("SELECT * FROM contacts WHERE name = :name LIMIT 1")
    suspend fun findByName(name: String): ContactEntity?

    @Query("""SELECT * FROM contacts WHERE aliases LIKE '%"' || :alias || '"%'""")
    suspend fun findByAlias(alias: String): List<ContactEntity>
}