package ru.scooblydoon.thunbudget

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

class WidgetQuickEntryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val budgetPreferences = applicationContext.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
        if (BudgetStorageBackendSelection.isMigrationLocked(budgetPreferences)) {
            Toast.makeText(
                this,
                "Перенос данных бюджета выполняется. Быстрый ввод временно недоступен.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        window.setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.attributes = window.attributes.apply { dimAmount = 0.46f }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).roundToInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        val store = BudgetStore(applicationContext)
        setContent {
            val dark = remember { store.loadDarkTheme() }
            val palette = if (dark) ThunBudgetPalette.Dark else ThunBudgetPalette.Light
            val colors = if (dark) {
                darkColorScheme(
                    primary = palette.primary,
                    onPrimary = palette.onPrimary,
                    background = palette.background,
                    surface = palette.surface,
                    surfaceVariant = palette.surfaceVariant,
                    onSurface = palette.onSurface,
                    onSurfaceVariant = palette.onSurfaceVariant,
                    error = palette.danger,
                    outline = palette.outline
                )
            } else {
                lightColorScheme(
                    primary = palette.primary,
                    onPrimary = palette.onPrimary,
                    background = palette.background,
                    surface = palette.surface,
                    surfaceVariant = palette.surfaceVariant,
                    onSurface = palette.onSurface,
                    onSurfaceVariant = palette.onSurfaceVariant,
                    error = palette.danger,
                    outline = palette.outline
                )
            }
            ThunBudgetTheme(colorScheme = colors, shapes = Shapes()) {
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalThunBudgetDialogFields provides true
                ) {
                    WidgetQuickEntryScreen(
                        darkTheme = dark,
                        onClose = { finish() }
                    )
                }
            }
        }
    }
}

@Composable
private fun WidgetQuickEntryScreen(
    darkTheme: Boolean,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val store = remember(context) { BudgetStore(context.applicationContext) }
    val mainDataSources = remember(context, store) {
        BudgetMainDataSourceSetFactory.create(context.applicationContext, store)
    }
    var categories by remember { mutableStateOf(emptyList<BudgetCategory>()) }
    val categoryNames = remember(categories) { categories.map { it.name } }
    var dataLoaded by remember { mutableStateOf(false) }
    var dataLoadError by remember { mutableStateOf<String?>(null) }
    val screenScope = rememberCoroutineScope()
    val preferences = remember(context) {
        context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
    }
    val aliases = remember(preferences) {
        AssistantRecognitionRepository(preferences).loadCategoryAliases()
    }
    val today = remember { LocalDate.now() }
    val recognizer = remember(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            null
        }
    }
    DisposableEffect(recognizer) {
        onDispose { recognizer?.destroy() }
    }

    var kind by remember { mutableStateOf(QuickEntryKind.EXPENSE) }
    var title by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Продукты") }
    var dateDigits by remember { mutableStateOf(today.format(DateTimeFormatter.ofPattern("ddMMyyyy"))) }
    var commandText by remember { mutableStateOf("") }
    var sourcePhrase by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var isListening by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var categoryExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(mainDataSources) {
        try {
            val snapshot = mainDataSources.screen.load()
            categories = snapshot.categories.filterNot {
                it.name.equals("Перенос средств", ignoreCase = true)
            }
            category = categories.firstOrNull()?.name ?: "Продукты"
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            dataLoadError = error.message ?: "Не удалось загрузить данные бюджета."
        } finally {
            dataLoaded = true
        }
    }

    fun applyDraft(draft: QuickEntryDraft) {
        kind = draft.kind
        title = draft.title
        amount = draft.amount.toLong().takeIf { it.toDouble() == draft.amount }?.toString()
            ?: draft.amount.toString()
        draft.category?.let { category = it }
        dateDigits = voiceDateDigits(draft.date.toString())
        sourcePhrase = draft.sourcePhrase
        commandText = draft.sourcePhrase
        message = null
    }

    fun interpretPhrase(phrase: String) {
        if (!dataLoaded || dataLoadError != null) {
            message = dataLoadError ?: "Данные бюджета ещё загружаются."
            return
        }
        when (val result = QuickEntryCommandInterpreter.interpret(
            phrase = phrase,
            availableCategories = categoryNames,
            today = today,
            userCategoryAliases = aliases
        )) {
            is QuickEntryInterpretation.Ready -> applyDraft(result.draft)
            is QuickEntryInterpretation.NeedsClarification -> {
                sourcePhrase = null
                message = result.message
            }
        }
    }

    fun startRecognition() {
        if (!dataLoaded || dataLoadError != null) {
            message = dataLoadError ?: "Данные бюджета ещё загружаются."
            return
        }
        val speechRecognizer = recognizer
        if (speechRecognizer == null) {
            isListening = false
            message = "На устройстве нет доступного локального распознавания речи. Проверь офлайн-пакет русского языка или используй ручной ввод."
            return
        }
        isListening = true
        message = "Слушаю…"
        startOfflineSpeechRecognition(
            context = context,
            recognizer = speechRecognizer,
            onResult = { recognitionCandidates ->
                isListening = false
                val alternatives = recognitionCandidates.map { it.text }
                val interpretations = alternatives.map { phrase ->
                    phrase to QuickEntryCommandInterpreter.interpret(
                        phrase = phrase,
                        availableCategories = categoryNames,
                        today = today,
                        userCategoryAliases = aliases
                    )
                }
                val ready = interpretations.firstOrNull { it.second is QuickEntryInterpretation.Ready }
                if (ready != null) {
                    val draft = (ready.second as QuickEntryInterpretation.Ready).draft
                    applyDraft(draft)
                } else {
                    val firstClarification = interpretations.firstOrNull()?.second
                    message = when (firstClarification) {
                        is QuickEntryInterpretation.NeedsClarification -> firstClarification.message
                        else -> "Не удалось разобрать команду. Попробуй сказать: «Добавь расход 1 500 рублей на продукты»."
                    } + if (alternatives.isNotEmpty()) "\nРаспознано: ${alternatives.first()}" else ""
                }
            },
            onError = { code ->
                isListening = false
                message = "Не удалось распознать речь (код $code). Попробуй ещё раз или используй ручной ввод."
            }
        )
    }

    val microphonePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startRecognition()
        else message = "Для голосового ввода необходимо разрешить доступ к микрофону."
    }

    fun saveEntry() {
        if (saving) return
        val parsedAmount = amount.replace(',', '.').toDoubleOrNull()
        val parsedDate = parseUserDate(dateDigits)
        when {
            !dataLoaded -> message = dataLoadError ?: "Данные бюджета ещё загружаются."
            dataLoadError != null -> message = dataLoadError
            title.isBlank() -> message = "Укажи название операции."
            parsedAmount == null || !parsedAmount.isFinite() || parsedAmount <= 0.0 ||
                parsedAmount > 100_000_000.0 -> message = "Укажи корректную сумму больше нуля."
            parsedDate == null -> message = "Проверь дату. Используй формат ДД.ММ.ГГГГ."
            parsedDate.isAfter(today.plusDays(366)) -> message = "Дата операции слишком далеко в будущем."
            kind == QuickEntryKind.EXPENSE && categoryNames.none { it.equals(category, ignoreCase = true) } ->
                message = "Выбери категорию расхода."
            else -> {
                saving = true
                screenScope.launch {
                    try {
                        BudgetStorageBackendSelection.withFinancialStoreWriteGate {
                            val currentPreferences = context.getSharedPreferences("thunbudget", Context.MODE_PRIVATE)
                            check(!BudgetStorageBackendSelection.isMigrationLocked(currentPreferences)) {
                                "Перенос данных бюджета уже начался. Повтори ввод после его завершения."
                            }
                            val selectedBackend = BudgetStorageBackendSelection.resolve(
                                currentPreferences.getBoolean(BudgetStorageBackendSelection.ROOM_SELECTED_KEY, false)
                            )
                            check(selectedBackend == mainDataSources.backend) {
                                "Хранилище бюджета изменилось во время ввода. Закрой и заново открой быстрый ввод."
                            }

                            // Re-read under the shared gate so this quick-entry write either
                            // completes before the migration snapshot or is rejected after cutover.
                            val latestSnapshot = mainDataSources.screen.load()
                            if (kind == QuickEntryKind.EXPENSE) {
                                val selectedCategory = latestSnapshot.categories.firstOrNull {
                                    it.name.equals(category, ignoreCase = true) &&
                                        !it.name.equals("Перенос средств", ignoreCase = true)
                                } ?: error("Выбранная категория больше не существует. Обнови список категорий.")

                                val currentExpenses = latestSnapshot.expenses
                                val nextId = max(
                                    System.currentTimeMillis(),
                                    (currentExpenses.maxOfOrNull { it.id } ?: 0L) + 1L
                                )
                                val updatedExpenses = (
                                    currentExpenses + Expense(
                                        id = nextId,
                                        title = title.trim(),
                                        category = selectedCategory.name,
                                        amount = parsedAmount,
                                        date = parsedDate.toString()
                                    )
                                ).sortedWith(compareByDescending<Expense> { it.date }.thenByDescending { it.id })

                                if (mainDataSources.backend ==
                                    BudgetStorageBackendSelection.Backend.SHARED_PREFERENCES
                                ) {
                                    withContext(Dispatchers.IO) { store.prepareUndoSnapshot() }
                                }
                                mainDataSources.expenses.save(updatedExpenses)
                            } else {
                                val period = ReportingPeriodCalculator.periodFor(
                                    parsedDate,
                                    latestSnapshot.reportingFirstStartDay,
                                    latestSnapshot.reportingFirstEndDay
                                )
                                mainDataSources.income.add(
                                    title = title.trim(),
                                    amount = parsedAmount,
                                    date = parsedDate.toString(),
                                    start = period.start.toString(),
                                    end = period.end.toString(),
                                    isAdditional = true
                                )
                            }
                        }

                        BudgetWidgetProvider.refreshAll(context.applicationContext)
                        Toast.makeText(
                            context,
                            if (kind == QuickEntryKind.EXPENSE) "Расход сохранён" else "Доход сохранён",
                            Toast.LENGTH_SHORT
                        ).show()
                        activity?.finish()
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        saving = false
                        message = error.message ?: "Не удалось сохранить операцию."
                    }
                }
            }
        }
    }

    val palette = if (darkTheme) ThunBudgetPalette.Dark else ThunBudgetPalette.Light
    val fieldColors = themedDialogOutlinedTextFieldColors()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Transparent),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(26.dp),
            color = palette.dialogSurface,
            contentColor = palette.onSurface,
            border = BorderStroke(1.dp, palette.dialogOutline.copy(alpha = if (darkTheme) 0.42f else 0.28f)),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.SmartToy, contentDescription = null, tint = palette.primary)
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            "Быстрый ввод",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "ThunBudget · операция останется черновиком до сохранения",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onClose) {
                        Icon(Icons.Outlined.Close, contentDescription = "Закрыть")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = kind == QuickEntryKind.EXPENSE,
                        onClick = {
                            kind = QuickEntryKind.EXPENSE
                            sourcePhrase = null
                            message = null
                        },
                        label = { Text("Расход") }
                    )
                    FilterChip(
                        selected = kind == QuickEntryKind.INCOME,
                        onClick = {
                            kind = QuickEntryKind.INCOME
                            sourcePhrase = null
                            message = null
                        },
                        label = { Text("Доход") }
                    )
                }

                OutlinedTextField(
                    value = commandText,
                    onValueChange = { commandText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Команда помощнику") },
                    placeholder = {
                        Text(
                            if (kind == QuickEntryKind.EXPENSE)
                                "Добавь расход 1 500 ₽ на продукты"
                            else
                                "Добавь доход 54 тысячи рублей"
                        )
                    },
                    minLines = 1,
                    maxLines = 2,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                if (ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                ) startRecognition()
                                else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                            },
                            enabled = dataLoaded && dataLoadError == null && !isListening
                        ) {
                            Icon(
                                Icons.Outlined.Mic,
                                contentDescription = "Голосовой ввод",
                                tint = if (isListening) palette.danger else palette.primary
                            )
                        }
                    },
                    colors = fieldColors
                )
                Button(
                    onClick = { interpretPhrase(commandText) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = dataLoaded && dataLoadError == null && commandText.isNotBlank() && !isListening,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.primary,
                        contentColor = palette.onPrimary
                    )
                ) {
                    Text("Разобрать команду")
                }
                if (!dataLoaded && dataLoadError == null) {
                    Text("Загружаем данные бюджета…", color = palette.onSurfaceVariant)
                }
                if (dataLoadError != null) {
                    Text(
                        "Не удалось загрузить данные бюджета: $dataLoadError",
                        color = palette.danger,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (isListening) {
                    Text("Слушаю… Говори спокойно и назови сумму и назначение.", color = palette.primary)
                }
                if (sourcePhrase != null) {
                    Text(
                        "Распознано: $sourcePhrase",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onSurfaceVariant
                    )
                }

                Text(
                    if (kind == QuickEntryKind.EXPENSE) "Проверь расход" else "Проверь доход",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(80) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (kind == QuickEntryKind.EXPENSE) "Описание" else "Название поступления") },
                    singleLine = true,
                    colors = fieldColors
                )
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it.filter { ch -> ch.isDigit() || ch == ',' || ch == '.' } },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Сумма, ₽") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    colors = fieldColors
                )
                if (kind == QuickEntryKind.EXPENSE) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = category,
                            onValueChange = {},
                            modifier = Modifier.fillMaxWidth(),
                            readOnly = true,
                            label = { Text("Категория") },
                            trailingIcon = {
                                IconButton(onClick = { categoryExpanded = true }) {
                                    Icon(
                                        Icons.Outlined.ArrowDropDown,
                                        contentDescription = "Выбрать категорию"
                                    )
                                }
                            },
                            colors = fieldColors
                        )
                        androidx.compose.material3.DropdownMenu(
                            expanded = categoryExpanded,
                            onDismissRequest = { categoryExpanded = false }
                        ) {
                            categories.forEach { item ->
                                DropdownMenuItem(
                                    text = { Text(item.name) },
                                    onClick = {
                                        category = item.name
                                        categoryExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = dateDigits,
                    onValueChange = { dateDigits = it.filter(Char::isDigit).take(8) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Дата операции") },
                    placeholder = { Text("ДД.ММ.ГГГГ") },
                    visualTransformation = DateDigitsVisualTransformation,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    colors = fieldColors
                )

                if (kind == QuickEntryKind.INCOME) {
                    Text(
                        "Поступление будет добавлено как дополнительный доход текущего для выбранной даты отчётного периода.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.onSurfaceVariant
                    )
                }
                if (message != null) {
                    Text(
                        message!!,
                        color = palette.danger,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onClose,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.dialogField,
                            contentColor = palette.onSurface
                        )
                    ) {
                        Text("Отмена")
                    }
                    Button(
                        onClick = { saveEntry() },
                        modifier = Modifier.weight(1.25f),
                        enabled = dataLoaded && dataLoadError == null && !saving,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.primary,
                            contentColor = palette.onPrimary
                        )
                    ) {
                        Text(if (saving) "Сохранение…" else "Сохранить")
                    }
                }
            }
        }
    }
}
