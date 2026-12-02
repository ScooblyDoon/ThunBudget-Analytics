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
            execSQL(
                """INSERT INTO expenses (id, title, categoryName, amountMinorUnits, dateIso)
                   VALUES (901, 'Покупка до обновления', 'Продукты', 12345, '2026-11-10')"""
            )
            execSQL(
                """INSERT INTO income_entries (
                       id, title, amountMinorUnits, dateIso, periodStartIso, periodEndIso,
                       isLegacyAggregate, isCarryover, isAdditional, linkedExpenseId
                   ) VALUES (
                       'income-before-upgrade', 'Доход до обновления', 987654,
                       '2026-11-12', '2026-11-09', '2026-11-23', 0, 0, 0, NULL
                   )"""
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

            migrated.query(
                "SELECT id, amountMinorUnits FROM expenses WHERE id = 901"
            ).use { cursor ->
                check(cursor.moveToFirst())
                assertEquals(901L, cursor.getLong(0))
                assertEquals(12_345L, cursor.getLong(1))
            }
            migrated.query(
                "SELECT id, amountMinorUnits FROM income_entries WHERE id = 'income-before-upgrade'"
            ).use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("income-before-upgrade", cursor.getString(0))
                assertEquals(987_654L, cursor.getLong(1))
            }
        } finally {
            migrated.close()
            InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(databaseName)
        }
    }
}
