package com.sms2sheets.app.data.backup

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.sms2sheets.app.data.db.AppDatabase
import com.sms2sheets.app.data.db.InsertPosition
import com.sms2sheets.app.data.db.MatchMode
import com.sms2sheets.app.data.db.RoutingRuleEntity
import com.sms2sheets.app.data.db.SheetDestinationEntity
import com.sms2sheets.app.data.model.SheetColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BackupExportResult(
    val success: Boolean,
    val destinationsCount: Int = 0,
    val rulesCount: Int = 0,
    val message: String
)

data class BackupRestoreResult(
    val success: Boolean,
    val destinationsRestored: Int = 0,
    val destinationsSkipped: Int = 0,
    val rulesRestored: Int = 0,
    val rulesSkipped: Int = 0,
    val message: String
)

class BackupManager(private val database: AppDatabase) {

    private val destinationDao = database.sheetDestinationDao()
    private val ruleDao = database.routingRuleDao()

    suspend fun exportToUri(context: Context, uri: Uri): BackupExportResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val destinations = destinationDao.getAll().sortedBy { it.createdAt }
                val rules = ruleDao.getAll().sortedBy { it.createdAt }
                val json = buildBackupJson(destinations, rules)

                val outputStream = context.contentResolver.openOutputStream(uri)
                    ?: error("Could not open selected file for writing")

                outputStream.use { stream ->
                    stream.write(json.toByteArray(Charsets.UTF_8))
                    stream.flush()
                }

                BackupExportResult(
                    success = true,
                    destinationsCount = destinations.size,
                    rulesCount = rules.size,
                    message = "Backup saved: ${destinations.size} sheet(s) and ${rules.size} rule(s)"
                )
            }.getOrElse { err ->
                BackupExportResult(
                    success = false,
                    message = "Backup failed: ${err.localizedMessage ?: "Unable to write file"}"
                )
            }
        }

    suspend fun importFromUri(context: Context, uri: Uri): BackupRestoreResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Could not open selected backup file")

                val rawJson = inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                restoreFromJson(rawJson)
            }.getOrElse { err ->
                BackupRestoreResult(
                    success = false,
                    message = "Restore failed: ${err.localizedMessage ?: "Invalid backup file"}"
                )
            }
        }

    internal fun buildBackupJson(
        destinations: List<SheetDestinationEntity>,
        rules: List<RoutingRuleEntity>,
        exportedAtMillis: Long = System.currentTimeMillis()
    ): String {
        val destNameById = destinations.associate { it.id to it.name }

        val destinationsArray = JSONArray()
        destinations.forEach { dest ->
            destinationsArray.put(
                JSONObject().apply {
                    put("id", dest.id)
                    put("name", dest.name)
                    put("webAppUrl", dest.webAppUrl)
                    put("spreadsheetId", dest.spreadsheetId)
                    put("sheetTabName", dest.sheetTabName)
                    put("secretToken", dest.secretToken)
                    put("createdAt", dest.createdAt)
                }
            )
        }

        val rulesArray = JSONArray()
        rules.forEach { rule ->
            rulesArray.put(
                JSONObject().apply {
                    put("name", rule.name)
                    put("senderFilter", rule.senderFilter)
                    put("matchMode", rule.matchMode.name)
                    put("keywordFilter", rule.keywordFilter)
                    put("destinationId", rule.destinationId)
                    put("destinationName", destNameById[rule.destinationId].orEmpty())
                    put("targetTabOverride", rule.targetTabOverride)
                    put("extractAmount", rule.extractAmount)
                    put("extractOtp", rule.extractOtp)
                    put("customRegex", rule.customRegex)
                    put("selectedColumns", rule.selectedColumns)
                    put("autoSyncEnabled", rule.autoSyncEnabled)
                    put("isEnabled", rule.isEnabled)
                    put("insertPosition", rule.insertPosition.name)
                    put("createdAt", rule.createdAt)
                }
            )
        }

        return JSONObject().apply {
            put("app", BACKUP_APP_ID)
            put("backupVersion", BACKUP_VERSION)
            put("exportedAt", exportedAtMillis)
            put("destinations", destinationsArray)
            put("rules", rulesArray)
        }.toString(2)
    }

    internal suspend fun restoreFromJson(rawJson: String): BackupRestoreResult {
        val root = JSONObject(rawJson)
        val appTag = root.optString("app", "")
        if (appTag.isNotBlank() && appTag != BACKUP_APP_ID) {
            return BackupRestoreResult(
                success = false,
                message = "Restore failed: file is not an SMS to Sheets backup"
            )
        }

        if (!root.has("destinations") && !root.has("rules")) {
            return BackupRestoreResult(
                success = false,
                message = "Restore failed: backup file is missing destinations and rules"
            )
        }

        val destArray = root.optJSONArray("destinations") ?: JSONArray()
        val ruleArray = root.optJSONArray("rules") ?: JSONArray()

        if (destArray.length() == 0 && ruleArray.length() == 0) {
            return BackupRestoreResult(
                success = true,
                message = "Backup file is empty (0 sheets, 0 rules)"
            )
        }

        var destRestored = 0
        var destSkipped = 0
        var rulesRestored = 0
        var rulesSkipped = 0

        database.withTransaction {
            val existingDestinations = destinationDao.getAll().toMutableList()
            val oldIdToNewId = mutableMapOf<Long, Long>()
            val destNameToNewId = mutableMapOf<String, Long>()
            existingDestinations.forEach { dest ->
                destNameToNewId[dest.name.trim().lowercase()] = dest.id
            }

            for (i in 0 until destArray.length()) {
                val obj = destArray.optJSONObject(i) ?: continue
                val oldId = obj.optLong("id", -1L)
                val name = obj.optString("name", "").trim()
                val webAppUrl = obj.optString("webAppUrl", "").trim()
                val spreadsheetId = obj.optString("spreadsheetId", "").trim()
                val sheetTabName = obj.optString("sheetTabName", "SMS_Logs").trim().ifEmpty { "SMS_Logs" }
                val secretToken = obj.optString("secretToken", "").trim()
                val createdAt = obj.optLong("createdAt", System.currentTimeMillis())

                if (name.isEmpty() || webAppUrl.isEmpty()) {
                    destSkipped++
                    continue
                }

                val existing = existingDestinations.firstOrNull {
                    it.name.trim().equals(name, ignoreCase = true) &&
                        it.webAppUrl.trim() == webAppUrl &&
                        it.spreadsheetId.trim() == spreadsheetId &&
                        it.sheetTabName.trim() == sheetTabName
                }

                val targetId = if (existing != null) {
                    if (existing.secretToken != secretToken && secretToken.isNotEmpty()) {
                        destinationDao.upsert(existing.copy(secretToken = secretToken))
                        destRestored++
                    } else {
                        destSkipped++
                    }
                    existing.id
                } else {
                    val insertedEntity = SheetDestinationEntity(
                        id = 0L,
                        name = name,
                        webAppUrl = webAppUrl,
                        spreadsheetId = spreadsheetId,
                        sheetTabName = sheetTabName,
                        secretToken = secretToken,
                        createdAt = createdAt
                    )
                    val newId = destinationDao.upsert(insertedEntity)
                    existingDestinations.add(insertedEntity.copy(id = newId))
                    destRestored++
                    newId
                }

                if (oldId >= 0L) {
                    oldIdToNewId[oldId] = targetId
                }
                destNameToNewId[name.lowercase()] = targetId
            }

            val existingRules = ruleDao.getAll().toMutableList()

            for (i in 0 until ruleArray.length()) {
                val obj = ruleArray.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val senderFilter = obj.optString("senderFilter", "").trim()
                if (name.isEmpty() || senderFilter.isEmpty()) {
                    rulesSkipped++
                    continue
                }

                val oldDestId = obj.optLong("destinationId", -1L)
                val destName = obj.optString("destinationName", "").trim().lowercase()
                val mappedDestId = oldIdToNewId[oldDestId] ?: destNameToNewId[destName]
                if (mappedDestId == null) {
                    rulesSkipped++
                    continue
                }

                val matchMode = runCatching {
                    MatchMode.valueOf(obj.optString("matchMode", MatchMode.CONTAINS.name))
                }.getOrDefault(MatchMode.CONTAINS)

                val insertPosition = runCatching {
                    InsertPosition.valueOf(obj.optString("insertPosition", InsertPosition.BOTTOM.name))
                }.getOrDefault(InsertPosition.BOTTOM)

                val keywordFilter = obj.optString("keywordFilter", "").trim()
                val targetTabOverride = obj.optString("targetTabOverride", "").trim()
                val extractAmount = obj.optBoolean("extractAmount", true)
                val extractOtp = obj.optBoolean("extractOtp", true)
                val customRegex = obj.optString("customRegex", "").trim()
                val selectedColumns = SheetColumn.serialize(
                    SheetColumn.deserialize(obj.optString("selectedColumns", ""))
                )
                val autoSyncEnabled = obj.optBoolean("autoSyncEnabled", true)
                val isEnabled = obj.optBoolean("isEnabled", true)
                val createdAt = obj.optLong("createdAt", System.currentTimeMillis())

                val existing = existingRules.firstOrNull {
                    it.name.trim().equals(name, ignoreCase = true) &&
                        it.senderFilter.trim() == senderFilter &&
                        it.matchMode == matchMode &&
                        it.keywordFilter.trim() == keywordFilter &&
                        it.destinationId == mappedDestId &&
                        it.targetTabOverride.trim() == targetTabOverride
                }

                if (existing != null) {
                    val updated = existing.copy(
                        extractAmount = extractAmount,
                        extractOtp = extractOtp,
                        customRegex = customRegex,
                        selectedColumns = selectedColumns,
                        autoSyncEnabled = autoSyncEnabled,
                        isEnabled = isEnabled,
                        insertPosition = insertPosition
                    )
                    if (updated != existing) {
                        ruleDao.update(updated)
                        rulesRestored++
                    } else {
                        rulesSkipped++
                    }
                } else {
                    val insertedRule = RoutingRuleEntity(
                        id = 0L,
                        name = name,
                        senderFilter = senderFilter,
                        matchMode = matchMode,
                        keywordFilter = keywordFilter,
                        destinationId = mappedDestId,
                        targetTabOverride = targetTabOverride,
                        extractAmount = extractAmount,
                        extractOtp = extractOtp,
                        customRegex = customRegex,
                        selectedColumns = selectedColumns,
                        autoSyncEnabled = autoSyncEnabled,
                        isEnabled = isEnabled,
                        insertPosition = insertPosition,
                        createdAt = createdAt
                    )
                    val newRuleId = ruleDao.upsert(insertedRule)
                    existingRules.add(insertedRule.copy(id = newRuleId))
                    rulesRestored++
                }
            }
        }

        val message = buildString {
            append("Restored $destRestored sheet(s) and $rulesRestored rule(s)")
            if (destSkipped > 0 || rulesSkipped > 0) {
                append(" ($destSkipped sheet(s), $rulesSkipped rule(s) unchanged/skipped)")
            }
        }

        return BackupRestoreResult(
            success = true,
            destinationsRestored = destRestored,
            destinationsSkipped = destSkipped,
            rulesRestored = rulesRestored,
            rulesSkipped = rulesSkipped,
            message = message
        )
    }

    companion object {
        const val BACKUP_APP_ID = "SmsToSheets"
        const val BACKUP_VERSION = 1
    }
}
