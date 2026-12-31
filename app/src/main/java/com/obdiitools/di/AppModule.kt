package com.obdiitools.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.obdiitools.data.OBDDatabase
import com.obdiitools.data.SessionDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "user_prefs")

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.dataStore

    @Provides
    @Singleton
    fun provideOBDDatabase(@ApplicationContext context: Context): OBDDatabase =
        Room.databaseBuilder(context, OBDDatabase::class.java, "obd_sessions.db")
            .addMigrations(OBDDatabase.MIGRATION_1_2, OBDDatabase.MIGRATION_2_3, OBDDatabase.MIGRATION_3_4, OBDDatabase.MIGRATION_4_5, OBDDatabase.MIGRATION_5_6, OBDDatabase.MIGRATION_6_7, OBDDatabase.MIGRATION_7_8, OBDDatabase.MIGRATION_8_9, OBDDatabase.MIGRATION_9_10, OBDDatabase.MIGRATION_10_11, OBDDatabase.MIGRATION_11_12, OBDDatabase.MIGRATION_12_13, OBDDatabase.MIGRATION_13_14, OBDDatabase.MIGRATION_14_15, OBDDatabase.MIGRATION_15_16, OBDDatabase.MIGRATION_16_17, OBDDatabase.MIGRATION_17_18, OBDDatabase.MIGRATION_18_19)
            .build()

    @Provides
    @Singleton
    fun provideSessionDao(db: OBDDatabase): SessionDao = db.sessionDao()
}
