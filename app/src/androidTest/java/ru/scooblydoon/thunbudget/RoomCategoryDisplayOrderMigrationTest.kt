package ru.scooblydoon.thunbudget

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomCategoryDisplayOrderMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ThunBudgetDatabase::class.java
    )

    @Test
    fun versionOneDatabaseGetsDeterministicCategoryOrderWithoutChangingFinancialValues() {
        val databaseName = "room-category-order-v1-to-v2.db"
        helper.createDatabase(databaseName, 1).apply {
            execSQL(
                """INSERT INTO categories (name, percent, protectedFromRedistribution)
                   VALUES ('Транспорт', 10.0, 1)"""
            )
            execSQL(
                """INSERT INTO categories (name, percent, protectedFromRedistribution)
                   VALUES ('Продукты', 25.0, 0)"""
            )
            execSQL(
                """INSERT INTO categories (name, percent, protectedFromRedistribution)
                   VALUES ('Жильё и ЖКХ', 20.0, NULL)"""
            )
            execSQL(
                """INSERT INTO manual_category_allocations (categoryName, percent, protectedFromRedistribution)
                   VALUES ('Транспорт', 10.0, 1)"""
            )
            execSQL(
                """INSERT INTO manual_category_allocations (categoryName, percent, protectedFromRedistribution)
                   VALUES ('Продукты', 25.0, 0)"""
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(
            databaseName,
            2,
            true,
            ThunBudgetDatabase.MIGRATION_1_2
        )
        try {
            val categoryRows = mutableListOf<Triple<String, Int, Double>>()
            migrated.query(
                "SELECT name, sortOrder, percent FROM categories ORDER BY sortOrder"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    categoryRows += Triple(cursor.getString(0), cursor.getInt(1), cursor.getDouble(2))
                }
            }
            assertEquals(
                listOf(
                    Triple("Жильё и ЖКХ", 0, 20.0),
                    Triple("Продукты", 1, 25.0),
                    Triple("Транспорт", 2, 10.0)
                ),
                categoryRows
            )

            val manualRows = mutableListOf<Pair<String, Int>>()
            migrated.query(
                "SELECT categoryName, sortOrder FROM manual_category_allocations ORDER BY sortOrder"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    manualRows += cursor.getString(0) to cursor.getInt(1)
                }
            }
            assertEquals(
                listOf(
                    "Продукты" to 0,
                    "Транспорт" to 1
                ),
                manualRows
            )
        } finally {
            migrated.close()
            InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(databaseName)
        }
    }
}
