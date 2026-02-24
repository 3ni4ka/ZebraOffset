package com.example.zebraoffset

import android.Manifest
import android.bluetooth.*
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.zebraoffset.ui.theme.ZebraOffsetTheme
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {

    private var nfcAdapter: NfcAdapter? = null
    private var bluetoothAdapter: BluetoothAdapter? = null

    // BLE
    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null

    // Очередь для ответов от принтера
    private val responseQueue = ConcurrentLinkedQueue<String>()
    private var isReceivingResponse = false
    private val responseHandler = Handler(Looper.getMainLooper())
    private var currentResponse = StringBuilder()

    // Состояние UI
    private var nfcMessage by mutableStateOf("Ожидание NFC метки...")
    private var macAddress by mutableStateOf("не найден")
    private var lastTagData by mutableStateOf("")
    private var connectionStatus by mutableStateOf("Отключено")
    private var offsetX by mutableStateOf("0")
    private var offsetY by mutableStateOf("0")
    private var darkness by mutableStateOf("0")
    private var tearOff by mutableStateOf("0")  // Новый параметр
    private var printerModel by mutableStateOf("")
    private var serialNumber by mutableStateOf("")
    private var isConnected by mutableStateOf(false)
    private var isSavingConfig by mutableStateOf(false)
    private var isApplyingConfig by mutableStateOf(false)
    private var isPrinting by mutableStateOf(false)

    // Состояние ошибок валидации
    private var offsetXError by mutableStateOf<String?>(null)
    private var offsetYError by mutableStateOf<String?>(null)
    private var darknessError by mutableStateOf<String?>(null)
    private var tearOffError by mutableStateOf<String?>(null)  // Новый параметр ошибки

    // Константы для пробной печати
    private val testDataMatrix = "_1020481132905438611260220100826_d02991118249_d02921262"
    private val testBatch = "0000"
    private val testNum = "1"
    private val testName = "Тон 00"

    // Внутренний буфер ответа принтера
    private var printerResponse = ""
    // Порядок чтения: 0=X, 1=Y, 2=darkness, 3=tearOff
    private var readStep = 0

    // Флаг для определения типа текущей операции
    private var isWaitingForSaveResponse = false

    companion object {
        private const val TAG = "ZebraNFC"
        private val ZEBRA_SERVICE_UUID = UUID.fromString("38eb4a80-c570-11e3-9507-0002a5d5c51b")
        private val ZEBRA_WRITE_UUID   = UUID.fromString("38eb4a82-c570-11e3-9507-0002a5d5c51b")
        private val ZEBRA_READ_UUID    = UUID.fromString("38eb4a81-c570-11e3-9507-0002a5d5c51b")
        private val CCCD_UUID          = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Команды для сохранения конфигурации
        private const val CMD_SAVE_CONFIG = "! U1 do \"device.reset\" \"save\"\r\n"
        private const val CMD_SAVE_CONFIG_ALT = "^JUS^XZ"
        private const val CMD_GET_SAVE_STATUS = "! U1 getvar \"device.reset\"\r\n"

        // Команды для печати
        private const val CMD_PRINT_LABEL = "~JE\r\n"
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange: status=$status, newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.d(TAG, "BLE подключено, запускаем discovery сервисов")
                    runOnUiThread { connectionStatus = "Поиск сервисов..." }
                    gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.d(TAG, "BLE отключено, status=$status")
                    bluetoothGatt?.close()
                    bluetoothGatt = null
                    writeCharacteristic = null
                    runOnUiThread {
                        isConnected = false
                        connectionStatus = "Отключено"
                        // Сбрасываем флаги операций
                        isApplyingConfig = false
                        isSavingConfig = false
                        isPrinting = false
                        isWaitingForSaveResponse = false
                        // Сбрасываем значения на 0 при отключении
                        offsetX = "0"
                        offsetY = "0"
                        darkness = "0"
                        tearOff = "0"  // Новый параметр
                        // Сбрасываем ошибки
                        offsetXError = null
                        offsetYError = null
                        darknessError = null
                        tearOffError = null  // Новый параметр
                        Log.d(TAG, "Значения сброшены на 0 из-за отключения")
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "onServicesDiscovered ошибка: $status")
                runOnUiThread { connectionStatus = "Ошибка поиска сервисов: $status" }
                return
            }

            Log.d(TAG, "Сервисы найдены:")
            gatt.services.forEach { service ->
                Log.d(TAG, "  Сервис: ${service.uuid}")
                service.characteristics.forEach { char ->
                    Log.d(TAG, "    Характеристика: ${char.uuid}, свойства: ${char.properties}")
                }
            }

            val zebraService = gatt.getService(ZEBRA_SERVICE_UUID)
            if (zebraService != null) {
                writeCharacteristic = zebraService.getCharacteristic(ZEBRA_WRITE_UUID)

                // Подписываемся на уведомления от read-характеристики
                val readChar = zebraService.getCharacteristic(ZEBRA_READ_UUID)
                if (readChar != null) {
                    gatt.setCharacteristicNotification(readChar, true)
                    val descriptor = readChar.getDescriptor(CCCD_UUID)
                    if (descriptor != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            @Suppress("DEPRECATION")
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            gatt.writeDescriptor(descriptor)
                        }
                        Log.d(TAG, "Подписка на уведомления включена")
                    }
                }

                runOnUiThread {
                    isConnected = true
                    connectionStatus = "Подключено (BLE)"
                    Toast.makeText(this@MainActivity, "Подключено! Читаем параметры...", Toast.LENGTH_SHORT).show()
                }

                // Автоматически читаем текущие параметры после подключения
                Thread.sleep(600)
                readCurrentSettings()

            } else {
                Log.w(TAG, "Zebra сервис не найден")
                runOnUiThread {
                    isConnected = false
                    connectionStatus = "Ошибка: сервис не найден"
                    Toast.makeText(this@MainActivity, "Сервис печати не найден", Toast.LENGTH_SHORT).show()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "Команда записана: ${characteristic.uuid}")
            } else {
                Log.e(TAG, "Ошибка записи: $status")
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Ошибка отправки: $status", Toast.LENGTH_SHORT).show()
                    // В случае ошибки разблокируем кнопки
                    isApplyingConfig = false
                    isSavingConfig = false
                    isPrinting = false
                    isWaitingForSaveResponse = false
                }
            }
        }

        // Для Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val response = value.toString(Charsets.UTF_8)
            Log.d(TAG, "onCharacteristicChanged (new): '$response'")
            runOnUiThread { handleCharacteristicResponse(response) }
        }

        // Для Android 12 и ниже (API < 33) — DEPRECATED, но необходим!
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val response = characteristic.value?.toString(Charsets.UTF_8) ?: return
            Log.d(TAG, "onCharacteristicChanged (legacy): '$response'")
            runOnUiThread { handleCharacteristicResponse(response) }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            Log.d(TAG, "onDescriptorWrite: status=$status, uuid=${descriptor.uuid}")
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "MTU изменён: $mtu, status=$status")
        }
    }

    private fun handleCharacteristicResponse(response: String) {
        if (isWaitingForSaveResponse) {
            handleSaveResponse(response)
        } else {
            printerResponse += response
            parseSettingsResponse(printerResponse)
        }
    }

    private fun handleSaveResponse(response: String) {
        Log.d(TAG, "Обработка ответа на сохранение: '$response'")

        // Принтер может вернуть различные ответы на команду сохранения
        when {
            response.contains("?") -> {
                // Некоторые принтеры возвращают "?" как подтверждение
                Log.d(TAG, "Получено подтверждение сохранения (?)")
                isSavingConfig = false
                isWaitingForSaveResponse = false
                Toast.makeText(this,
                    "Конфигурация сохранена в память принтера",
                    Toast.LENGTH_LONG).show()
            }
            response.contains("saved", ignoreCase = true) ||
                    response.contains("success", ignoreCase = true) ||
                    response.contains("done", ignoreCase = true) -> {
                Log.d(TAG, "Получено подтверждение сохранения")
                isSavingConfig = false
                isWaitingForSaveResponse = false
                Toast.makeText(this,
                    "Конфигурация сохранена в память принтера",
                    Toast.LENGTH_LONG).show()
            }
            response.isNotBlank() -> {
                // Если получили какой-то другой ответ, возможно это не связано с сохранением
                Log.d(TAG, "Получен неизвестный ответ, игнорируем для сохранения")
            }
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions.entries.all { it.value }
        if (granted) {
            Toast.makeText(this, "Разрешения получены", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Необходимы разрешения для Bluetooth и NFC", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()

        checkPermissions()
        updateNfcStatus()

        setContent {
            ZebraOffsetTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(
                        nfcMessage = nfcMessage,
                        macAddress = macAddress,
                        connectionStatus = connectionStatus,
                        printerModel = printerModel,
                        serialNumber = serialNumber,
                        offsetX = offsetX,
                        offsetY = offsetY,
                        darkness = darkness,
                        tearOff = tearOff,
                        offsetXError = offsetXError,
                        offsetYError = offsetYError,
                        darknessError = darknessError,
                        tearOffError = tearOffError,
                        isConnected = isConnected,
                        isSavingConfig = isSavingConfig,
                        isApplyingConfig = isApplyingConfig,
                        isPrinting = isPrinting,
                        onOffsetXChange = { newValue ->
                            offsetX = newValue
                            validateOffsetX(newValue)
                        },
                        onOffsetYChange = { newValue ->
                            offsetY = newValue
                            validateOffsetY(newValue)
                        },
                        onDarknessChange = { newValue ->
                            darkness = newValue
                            validateDarkness(newValue)
                        },
                        onTearOffChange = { newValue ->
                            tearOff = newValue
                            validateTearOff(newValue)
                        },
                        onConnectClick = { connectToPrinter() },
                        onDisconnectClick = { disconnectFromPrinter() },
                        onApplyOffsetClick = {
                            if (validateAllFields()) {
                                applySettings()
                            } else {
                                Toast.makeText(this@MainActivity,
                                    "Исправьте ошибки в полях",
                                    Toast.LENGTH_SHORT).show()
                            }
                        },
                        onSaveConfigClick = {
                            if (validateAllFields()) {
                                saveConfiguration()
                            } else {
                                Toast.makeText(this@MainActivity,
                                    "Исправьте ошибки в полях перед сохранением",
                                    Toast.LENGTH_SHORT).show()
                            }
                        },
                        onPrintTestClick = { printTestLabel() },
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }

        handleIntent(intent)
    }

    // Функции валидации
    private fun validateOffsetX(value: String) {
        offsetXError = when {
            value.isEmpty() -> "Поле не может быть пустым"
            !value.matches(Regex("^-?\\d+$")) -> "Только целые числа"
            else -> {
                try {
                    val intValue = value.toInt()
                    if (intValue < -1000 || intValue > 1000) {
                        "Значение должно быть в диапазоне -1000 до 1000"
                    } else null
                } catch (e: NumberFormatException) {
                    "Некорректное число"
                }
            }
        }
    }

    private fun validateOffsetY(value: String) {
        offsetYError = when {
            value.isEmpty() -> "Поле не может быть пустым"
            !value.matches(Regex("^-?\\d+$")) -> "Только целые числа"
            else -> {
                try {
                    val intValue = value.toInt()
                    if (intValue < -1000 || intValue > 1000) {
                        "Значение должно быть в диапазоне -1000 до 1000"
                    } else null
                } catch (e: NumberFormatException) {
                    "Некорректное число"
                }
            }
        }
    }

    private fun validateDarkness(value: String) {
        darknessError = when {
            value.isEmpty() -> "Поле не может быть пустым"
            !value.matches(Regex("^-?\\d*\\.?\\d+$")) -> "Только числа"
            else -> {
                try {
                    val floatValue = value.toFloat()
                    when {
                        floatValue < 0f -> "Значение не может быть меньше 0"
                        floatValue > 30f -> "Значение не может быть больше 30"
                        else -> null
                    }
                } catch (e: NumberFormatException) {
                    "Некорректное число"
                }
            }
        }
    }

    // Новая функция валидации для tear-off
    private fun validateTearOff(value: String) {
        tearOffError = when {
            value.isEmpty() -> "Поле не может быть пустым"
            !value.matches(Regex("^-?\\d+$")) -> "Только целые числа"
            else -> {
                try {
                    val intValue = value.toInt()
                    // Для ZD421 диапазон от -120 до 120 [citation:1]
                    if (intValue < -120 || intValue > 120) {
                        "Значение должно быть в диапазоне -120 до 120"
                    } else null
                } catch (e: NumberFormatException) {
                    "Некорректное число"
                }
            }
        }
    }

    private fun validateAllFields(): Boolean {
        validateOffsetX(offsetX)
        validateOffsetY(offsetY)
        validateDarkness(darkness)
        validateTearOff(tearOff)
        return offsetXError == null && offsetYError == null &&
                darknessError == null && tearOffError == null
    }

    /**
     * Получает текущую дату в формате MM.yyyy
     */
    private fun getCurrentDateFormatted(): String {
        val dateFormat = SimpleDateFormat("MM.yyyy", Locale.getDefault())
        return dateFormat.format(Date())
    }

    /**
     * Получает дату через год в формате MM.yyyy
     */
    private fun getDatePlusOneYearFormatted(): String {
        val calendar = Calendar.getInstance()
        calendar.add(Calendar.YEAR, 1)
        val dateFormat = SimpleDateFormat("MM.yyyy", Locale.getDefault())
        return dateFormat.format(calendar.time)
    }

    /**
     * Функция для печати тестовой этикетки с использованием шаблона BOX.ZPL
     * и подстановкой данных
     */
    private fun printTestLabel() {
        val gatt = bluetoothGatt
        val characteristic = writeCharacteristic
        if (gatt == null || characteristic == null) {
            Toast.makeText(this, "Сначала подключитесь к принтеру", Toast.LENGTH_SHORT).show()
            return
        }

        // Устанавливаем флаг печати
        isPrinting = true

        Toast.makeText(this,
            "Отправка на печать...",
            Toast.LENGTH_SHORT).show()

        Log.d(TAG, "=== Печать тестовой этикетки ===")

        // Формируем XML для печати с подстановкой данных
        val printXml = buildPrintXml()

        Log.d(TAG, "XML для печати:\n$printXml")

        Thread {
            try {
                // Отправляем XML команду для печати с использованием шаблона BOX.ZPL
                sendCommand(gatt, characteristic, printXml)
                Thread.sleep(500)

                runOnUiThread {
                    Toast.makeText(this@MainActivity,
                        "Этикетка отправлена на печать",
                        Toast.LENGTH_SHORT).show()
                    isPrinting = false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка при печати", e)
                runOnUiThread {
                    Toast.makeText(this@MainActivity,
                        "Ошибка печати: ${e.message}",
                        Toast.LENGTH_SHORT).show()
                    isPrinting = false
                }
            }
        }.start()
    }

    /**
     * Формирует XML для печати с подстановкой данных
     * Используются константные значения и автоматически вычисляемые даты
     */
    private fun buildPrintXml(): String {
        val printerName = printerModel.ifEmpty { "ZebraPrinter" }
        val dateManufacture = getCurrentDateFormatted()
        val dateExp = getDatePlusOneYearFormatted()

        return """<?xml version="1.0" standalone="no"?>
<!DOCTYPE labels SYSTEM "label.dtd">
<labels _FORMAT="E:box.ZPL" _QUANTITY="1" _PRINTERNAME="$printerName" _JOBNAME="$printerName">
  <label>
    <variable name="datamatrix">$testDataMatrix</variable>
    <variable name="batch">$testBatch</variable>
    <variable name="num">$testNum</variable>
    <variable name="date_manufacture">$dateManufacture</variable>
    <variable name="date_exp">$dateExp</variable>
    <variable name="name">$testName</variable>
  </label>
</labels>"""
    }

    private fun checkPermissions() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.BLUETOOTH)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADMIN) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.BLUETOOTH_ADMIN)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (permissions.isNotEmpty()) requestPermissionLauncher.launch(permissions.toTypedArray())
    }

    private fun updateNfcStatus() {
        nfcMessage = when {
            nfcAdapter == null -> "NFC не поддерживается"
            !nfcAdapter!!.isEnabled -> "Включите NFC"
            else -> "NFC готов. Поднесите телефон к принтеру"
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.d(TAG, "onNewIntent: ${intent.action}")
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        enableForegroundDispatch()
    }

    override fun onPause() {
        super.onPause()
        disableForegroundDispatch()
    }

    override fun onDestroy() {
        super.onDestroy()
        bluetoothGatt?.close()
        bluetoothGatt = null
    }

    private fun enableForegroundDispatch() {
        val adapter = nfcAdapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "NFC недоступен или выключен")
            return
        }
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                android.app.PendingIntent.getActivity(this, 0, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
            } else {
                android.app.PendingIntent.getActivity(this, 0, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            }
            adapter.enableForegroundDispatch(this, pendingIntent, null, null)
            Log.d(TAG, "Foreground dispatch включен")
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка включения foreground dispatch", e)
        }
    }

    private fun disableForegroundDispatch() {
        try {
            nfcAdapter?.disableForegroundDispatch(this)
            Log.d(TAG, "Foreground dispatch выключен")
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка выключения foreground dispatch", e)
        }
    }

    private fun handleIntent(intent: Intent) {
        Log.d(TAG, "handleIntent: ${intent.action}")
        when (intent.action) {
            NfcAdapter.ACTION_NDEF_DISCOVERED,
            NfcAdapter.ACTION_TECH_DISCOVERED,
            NfcAdapter.ACTION_TAG_DISCOVERED -> {
                val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
                }
                tag?.let { processNfcTag(it) }
            }
        }
    }

    private fun processNfcTag(tag: Tag) {
        Log.d(TAG, "=== Обработка NFC тега ===")
        val tagId = bytesToHex(tag.id)
        nfcMessage = "Тег обнаружен!\nID: $tagId"

        Ndef.get(tag)?.let { ndef ->
            try {
                ndef.connect()
                ndef.ndefMessage?.let { parseNdefMessage(it) }
                ndef.close()
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка чтения NDEF", e)
            }
        }
        Toast.makeText(this, "NFC тег прочитан", Toast.LENGTH_SHORT).show()
        Log.d(TAG, "=== Конец обработки ===")
    }

    private fun parseNdefMessage(ndefMessage: NdefMessage) {
        ndefMessage.records.forEachIndexed { index, record -> parseNdefRecord(record, index) }
    }

    private fun parseNdefRecord(record: NdefRecord, index: Int) {
        val payload = record.payload
        try {
            val textPayload = String(payload)
            Log.d(TAG, "Запись #$index текст: $textPayload")
            parsePrinterInfo(textPayload)
        } catch (e: Exception) {
            Log.d(TAG, "Запись #$index не текст")
        }
    }

    private fun parsePrinterInfo(data: String) {
        "mBL=([0-9a-fA-F]{12})".toRegex().find(data)?.let {
            macAddress = it.groupValues[1].chunked(2).joinToString(":").uppercase()
            Log.d(TAG, "Найден MAC: $macAddress")
        }
        "c=([^&]+)".toRegex().find(data)?.let {
            printerModel = it.groupValues[1]
            Log.d(TAG, "Модель: $printerModel")
        }
        "s=([^&]+)".toRegex().find(data)?.let {
            serialNumber = it.groupValues[1]
            Log.d(TAG, "Серийный номер: $serialNumber")
        }
    }

    private fun connectToPrinter() {
        if (macAddress == "не найден") {
            Toast.makeText(this, "Сначала считайте NFC метку", Toast.LENGTH_SHORT).show()
            return
        }
        if (bluetoothAdapter?.isEnabled != true) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 1)
            return
        }

        val device = try {
            bluetoothAdapter?.getRemoteDevice(macAddress)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения устройства", e)
            null
        } ?: run {
            connectionStatus = "Ошибка: устройство не найдено"
            return
        }

        Log.d(TAG, "=== BLE подключение === MAC: ${device.address}, Type: ${device.type}")
        connectionStatus = "BLE подключение..."
        bluetoothGatt?.close()

        bluetoothGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(this, false, gattCallback)
        }
    }

    private fun disconnectFromPrinter() {
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        writeCharacteristic = null
        isConnected = false
        connectionStatus = "Отключено"

        // Сбрасываем флаги операций
        isSavingConfig = false
        isApplyingConfig = false
        isPrinting = false
        isWaitingForSaveResponse = false

        // Сбрасываем значения на 0 при отключении
        offsetX = "0"
        offsetY = "0"
        darkness = "0"
        tearOff = "0"

        // Сбрасываем ошибки
        offsetXError = null
        offsetYError = null
        darknessError = null
        tearOffError = null

        Toast.makeText(this, "Отключено от принтера", Toast.LENGTH_SHORT).show()

        Log.d(TAG, "Отключено от принтера, значения сброшены на 0")
    }

    private fun applySettings() {
        val gatt = bluetoothGatt
        val characteristic = writeCharacteristic
        if (gatt == null || characteristic == null) {
            Toast.makeText(this, "Сначала подключитесь к принтеру", Toast.LENGTH_SHORT).show()
            return
        }

        isApplyingConfig = true

        val xValue = offsetX.toInt().toString()
        val yValue = offsetY.toInt().toString()
        val darknessValue = darkness.toFloat().toString()
        val tearOffValue = try {
            tearOff.toInt().toString()  // Просто число, без padStart
        } catch (e: Exception) {
            "0"
        }

        Log.d(TAG, "Применяем для ZD421: X=$xValue, Y=$yValue, Darkness=$darknessValue, TearOff=$tearOffValue")

        Thread {
            try {
                sendCommand(gatt, characteristic, "! U1 setvar \"zpl.left_position\" \"$xValue\"\r\n")
                Thread.sleep(300)
                sendCommand(gatt, characteristic, "! U1 setvar \"zpl.label_top\" \"$yValue\"\r\n")
                Thread.sleep(300)
                sendCommand(gatt, characteristic, "! U1 setvar \"print.tone\" \"$darknessValue\"\r\n")
                Thread.sleep(300)
                sendCommand(gatt, characteristic, "! U1 setvar \"ezpl.tear_off\" \"$tearOffValue\"\r\n")  // ← исправлено
                Thread.sleep(500)

                readCurrentSettings()

                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Параметры применены", Toast.LENGTH_SHORT).show()
                    isApplyingConfig = false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка при применении параметров", e)
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Ошибка при применении параметров", Toast.LENGTH_SHORT).show()
                    isApplyingConfig = false
                }
            }
        }.start()
    }

    /**
     * Сохраняет текущую конфигурацию принтера в энергонезависимую память
     * Чтобы параметры сохранялись после перезагрузки
     */
    private fun saveConfiguration() {
        val gatt = bluetoothGatt
        val characteristic = writeCharacteristic
        if (gatt == null || characteristic == null) {
            Toast.makeText(this, "Сначала подключитесь к принтеру", Toast.LENGTH_SHORT).show()
            return
        }

        // Показываем индикатор сохранения
        isSavingConfig = true
        isWaitingForSaveResponse = true

        Toast.makeText(this,
            "Сохранение конфигурации в память принтера...",
            Toast.LENGTH_SHORT).show()

        Log.d(TAG, "=== Сохранение конфигурации ===")

        Thread {
            try {
                // Метод 1: SGD команда сохранения (основной метод)
                Log.d(TAG, "Отправка команды сохранения (SGD)")
                sendCommand(gatt, characteristic, CMD_SAVE_CONFIG)
                Thread.sleep(500)

                // Метод 2: Альтернативная команда для надежности
                Log.d(TAG, "Отправка альтернативной команды (ZPL)")
                sendCommand(gatt, characteristic, CMD_SAVE_CONFIG_ALT)
                Thread.sleep(500)

                // Ждем ответ от принтера в течение 3 секунд
                // Если ответ не пришел, все равно считаем операцию завершенной
                Handler(Looper.getMainLooper()).postDelayed({
                    if (isWaitingForSaveResponse) {
                        Log.d(TAG, "Таймаут ожидания ответа, завершаем операцию")
                        isSavingConfig = false
                        isWaitingForSaveResponse = false
                        Toast.makeText(this@MainActivity,
                            "Конфигурация сохранена (без подтверждения)",
                            Toast.LENGTH_SHORT).show()
                    }
                }, 3000)

            } catch (e: Exception) {
                Log.e(TAG, "Ошибка при сохранении конфигурации", e)
                runOnUiThread {
                    isSavingConfig = false
                    isWaitingForSaveResponse = false
                    Toast.makeText(this@MainActivity,
                        "Ошибка сохранения: ${e.message}",
                        Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    // Список команд для последовательного чтения
    private val readCommands = listOf(
        "! U1 getvar \"zpl.left_position\"\r\n",
        "! U1 getvar \"zpl.label_top\"\r\n",
        "! U1 getvar \"print.tone\"\r\n",
        "! U1 getvar \"ezpl.tear_off\"\r\n"
    )

    private fun readCurrentSettings() {
        val gatt = bluetoothGatt ?: return
        val characteristic = writeCharacteristic ?: return

        printerResponse = ""
        readStep = 0
        Log.d(TAG, "Запрашиваем текущие параметры для ZD421")

        // Отправляем только первую команду, остальные — по цепочке после ответов
        Thread {
            sendCommand(gatt, characteristic, readCommands[0])
        }.start()
    }

    private fun parseSettingsResponse(response: String) {
        Log.d(TAG, "Парсим ответ (step=$readStep): '$response'")

        var cleanResponse = response.trim()
        if (cleanResponse.startsWith("\"") && cleanResponse.endsWith("\"")) {
            cleanResponse = cleanResponse.substring(1, cleanResponse.length - 1)
        }
        Log.d(TAG, "Очищенный ответ: '$cleanResponse'")

        if (cleanResponse == "?" || cleanResponse.isEmpty()) {
            Log.d(TAG, "Пропускаем нечисловой ответ")
            printerResponse = ""
            return
        }

        val gatt = bluetoothGatt
        val characteristic = writeCharacteristic

        try {
            when (readStep) {
                0 -> {
                    offsetX = cleanResponse.toFloat().toInt().toString()
                    validateOffsetX(offsetX)
                    Log.d(TAG, "Установлено X=$offsetX")
                    readStep = 1
                    printerResponse = ""
                    // Отправляем следующую команду
                    if (gatt != null && characteristic != null) {
                        Thread { sendCommand(gatt, characteristic, readCommands[1]) }.start()
                    }
                }
                1 -> {
                    offsetY = cleanResponse.toFloat().toInt().toString()
                    validateOffsetY(offsetY)
                    Log.d(TAG, "Установлено Y=$offsetY")
                    readStep = 2
                    printerResponse = ""
                    if (gatt != null && characteristic != null) {
                        Thread { sendCommand(gatt, characteristic, readCommands[2]) }.start()
                    }
                }
                2 -> {
                    darkness = cleanResponse.toFloat().toString()
                    validateDarkness(darkness)
                    Log.d(TAG, "Установлено Darkness=$darkness")
                    readStep = 3
                    printerResponse = ""
                    if (gatt != null && characteristic != null) {
                        Thread { sendCommand(gatt, characteristic, readCommands[3]) }.start()
                    }
                }
                3 -> {
                    tearOff = cleanResponse.toFloat().toInt().toString()
                    validateTearOff(tearOff)
                    Log.d(TAG, "Установлено TearOff=$tearOff")
                    readStep = 0
                    printerResponse = ""
                    // Всё прочитано
                    Log.d(TAG, "Все параметры успешно прочитаны")
                }
            }
        } catch (e: NumberFormatException) {
            Log.e(TAG, "Ошибка парсинга: '$cleanResponse'", e)
            val match = Regex("-?\\d+(?:\\.\\d+)?").find(cleanResponse)
            if (match != null) {
                // Рекурсивно обрабатываем найденное число
                parseSettingsResponse(match.value)
            } else {
                printerResponse = ""
            }
        }
    }

    private fun sendCommand(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, command: String) {
        Log.d(TAG, "Отправляем: $command")
        val data = command.toByteArray(Charsets.UTF_8)
        data.toList().chunked(20).forEachIndexed { i, chunk ->
            val bytes = chunk.toByteArray()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
            Log.d(TAG, "  Чанк $i: ${bytes.size} байт")
            Thread.sleep(60)
        }
    }

    private fun bytesToHex(bytes: ByteArray) = bytes.joinToString("") { "%02X".format(it) }
}

@Composable
fun MainScreen(
    nfcMessage: String,
    macAddress: String,
    connectionStatus: String,
    printerModel: String,
    serialNumber: String,
    offsetX: String,
    offsetY: String,
    darkness: String,
    tearOff: String,  // Новый параметр
    offsetXError: String?,
    offsetYError: String?,
    darknessError: String?,
    tearOffError: String?,  // Новый параметр ошибки
    isConnected: Boolean,
    isSavingConfig: Boolean,
    isApplyingConfig: Boolean,
    isPrinting: Boolean,
    onOffsetXChange: (String) -> Unit,
    onOffsetYChange: (String) -> Unit,
    onDarknessChange: (String) -> Unit,
    onTearOffChange: (String) -> Unit,  // Новый callback
    onConnectClick: () -> Unit,
    onDisconnectClick: () -> Unit,
    onApplyOffsetClick: () -> Unit,
    onSaveConfigClick: () -> Unit,
    onPrintTestClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    val colorScheme = MaterialTheme.colorScheme

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp)
    ) {
        // Заголовок
        Text(
            text = "Zebra Printer Manager",
            style = MaterialTheme.typography.headlineMedium,
            color = colorScheme.primary
        )

        Spacer(modifier = Modifier.height(16.dp))

        // NFC статус
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "NFC статус:",
                    style = MaterialTheme.typography.titleMedium,
                    color = colorScheme.onSurfaceVariant
                )
                Text(
                    text = nfcMessage,
                    color = colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Информация о принтере
        if (printerModel.isNotEmpty() || serialNumber.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = colorScheme.surfaceVariant
                )
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Информация о принтере:",
                        style = MaterialTheme.typography.titleMedium,
                        color = colorScheme.onSurfaceVariant
                    )
                    if (printerModel.isNotEmpty()) {
                        Text(
                            text = "Модель: $printerModel",
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                    if (serialNumber.isNotEmpty()) {
                        Text(
                            text = "Серийный номер: $serialNumber",
                            color = colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // MAC адрес
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (macAddress.contains(":"))
                    colorScheme.primary.copy(alpha = 0.2f)
                else
                    colorScheme.error.copy(alpha = 0.2f)
            )
        ) {
            Text(
                text = "MAC адрес: $macAddress",
                modifier = Modifier.padding(12.dp),
                color = if (macAddress.contains(":")) colorScheme.primary else colorScheme.error
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Bluetooth статус
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = when {
                    connectionStatus.contains("Подключено") -> colorScheme.primary.copy(alpha = 0.2f)
                    connectionStatus.contains("Ошибка") -> colorScheme.error.copy(alpha = 0.2f)
                    else -> colorScheme.surfaceVariant
                }
            )
        ) {
            Text(
                text = "Статус: $connectionStatus",
                modifier = Modifier.padding(12.dp),
                color = when {
                    connectionStatus.contains("Подключено") -> colorScheme.primary
                    connectionStatus.contains("Ошибка") -> colorScheme.error
                    else -> colorScheme.onSurfaceVariant
                }
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Кнопки подключения
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onConnectClick,
                enabled = !isConnected && macAddress.contains(":"),
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colorScheme.primary,
                    contentColor = colorScheme.onPrimary,
                    disabledContainerColor = colorScheme.surfaceVariant,
                    disabledContentColor = colorScheme.onSurfaceVariant
                )
            ) {
                Text("Подключиться")
            }

            Button(
                onClick = onDisconnectClick,
                enabled = isConnected,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colorScheme.error,
                    contentColor = colorScheme.onError,
                    disabledContainerColor = colorScheme.surfaceVariant,
                    disabledContentColor = colorScheme.onSurfaceVariant
                )
            ) {
                Text("Отключиться")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Параметры принтера
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "Параметры печати:",
                    style = MaterialTheme.typography.titleMedium,
                    color = colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = offsetX,
                    onValueChange = onOffsetXChange,
                    label = { Text("Смещение X (горизонталь)") },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    enabled = isConnected && !isApplyingConfig && !isSavingConfig && !isPrinting,
                    singleLine = true,
                    isError = offsetXError != null,
                    supportingText = offsetXError?.let {
                        { Text(it, color = colorScheme.error) }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colorScheme.primary,
                        unfocusedBorderColor = colorScheme.onSurfaceVariant,
                        errorBorderColor = colorScheme.error,
                        focusedLabelColor = colorScheme.primary,
                        unfocusedLabelColor = colorScheme.onSurfaceVariant,
                        errorLabelColor = colorScheme.error,
                        cursorColor = colorScheme.primary,
                        focusedTextColor = colorScheme.onSurface,
                        unfocusedTextColor = colorScheme.onSurface,
                        disabledTextColor = colorScheme.onSurface.copy(alpha = 0.38f),
                        disabledBorderColor = colorScheme.onSurface.copy(alpha = 0.12f),
                        disabledLabelColor = colorScheme.onSurface.copy(alpha = 0.38f)
                    )
                )

                OutlinedTextField(
                    value = offsetY,
                    onValueChange = onOffsetYChange,
                    label = { Text("Смещение Y (вертикаль)") },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    enabled = isConnected && !isApplyingConfig && !isSavingConfig && !isPrinting,
                    singleLine = true,
                    isError = offsetYError != null,
                    supportingText = offsetYError?.let {
                        { Text(it, color = colorScheme.error) }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colorScheme.primary,
                        unfocusedBorderColor = colorScheme.onSurfaceVariant,
                        errorBorderColor = colorScheme.error,
                        focusedLabelColor = colorScheme.primary,
                        unfocusedLabelColor = colorScheme.onSurfaceVariant,
                        errorLabelColor = colorScheme.error,
                        cursorColor = colorScheme.primary,
                        focusedTextColor = colorScheme.onSurface,
                        unfocusedTextColor = colorScheme.onSurface,
                        disabledTextColor = colorScheme.onSurface.copy(alpha = 0.38f),
                        disabledBorderColor = colorScheme.onSurface.copy(alpha = 0.12f),
                        disabledLabelColor = colorScheme.onSurface.copy(alpha = 0.38f)
                    )
                )

                OutlinedTextField(
                    value = darkness,
                    onValueChange = onDarknessChange,
                    label = { Text("Плотность печати (0-30)") },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    enabled = isConnected && !isApplyingConfig && !isSavingConfig && !isPrinting,
                    singleLine = true,
                    isError = darknessError != null,
                    supportingText = darknessError?.let {
                        { Text(it, color = colorScheme.error) }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colorScheme.primary,
                        unfocusedBorderColor = colorScheme.onSurfaceVariant,
                        errorBorderColor = colorScheme.error,
                        focusedLabelColor = colorScheme.primary,
                        unfocusedLabelColor = colorScheme.onSurfaceVariant,
                        errorLabelColor = colorScheme.error,
                        cursorColor = colorScheme.primary,
                        focusedTextColor = colorScheme.onSurface,
                        unfocusedTextColor = colorScheme.onSurface,
                        disabledTextColor = colorScheme.onSurface.copy(alpha = 0.38f),
                        disabledBorderColor = colorScheme.onSurface.copy(alpha = 0.12f),
                        disabledLabelColor = colorScheme.onSurface.copy(alpha = 0.38f)
                    )
                )

                // Новое поле для tear-off
                OutlinedTextField(
                    value = tearOff,
                    onValueChange = onTearOffChange,
                    label = { Text("Положение отрыва (-120 до 120)") },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    enabled = isConnected && !isApplyingConfig && !isSavingConfig && !isPrinting,
                    singleLine = true,
                    isError = tearOffError != null,
                    supportingText = tearOffError?.let {
                        { Text(it, color = colorScheme.error) }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colorScheme.primary,
                        unfocusedBorderColor = colorScheme.onSurfaceVariant,
                        errorBorderColor = colorScheme.error,
                        focusedLabelColor = colorScheme.primary,
                        unfocusedLabelColor = colorScheme.onSurfaceVariant,
                        errorLabelColor = colorScheme.error,
                        cursorColor = colorScheme.primary,
                        focusedTextColor = colorScheme.onSurface,
                        unfocusedTextColor = colorScheme.onSurface,
                        disabledTextColor = colorScheme.onSurface.copy(alpha = 0.38f),
                        disabledBorderColor = colorScheme.onSurface.copy(alpha = 0.12f),
                        disabledLabelColor = colorScheme.onSurface.copy(alpha = 0.38f)
                    )
                )

                Button(
                    onClick = onApplyOffsetClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    enabled = isConnected && !isApplyingConfig && !isSavingConfig && !isPrinting &&
                            offsetXError == null && offsetYError == null &&
                            darknessError == null && tearOffError == null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.primary,
                        contentColor = colorScheme.onPrimary,
                        disabledContainerColor = colorScheme.surfaceVariant,
                        disabledContentColor = colorScheme.onSurfaceVariant
                    )
                ) {
                    if (isApplyingConfig) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Применение...")
                        }
                    } else {
                        Text("Применить параметры")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Секция пробной печати
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = colorScheme.primary.copy(alpha = 0.1f)
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "Пробная печать (BOX.ZPL):",
                    style = MaterialTheme.typography.titleMedium,
                    color = colorScheme.primary
                )

                Button(
                    onClick = onPrintTestClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    enabled = isConnected && !isApplyingConfig && !isSavingConfig && !isPrinting,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.primary,
                        contentColor = colorScheme.onPrimary,
                        disabledContainerColor = colorScheme.surfaceVariant,
                        disabledContentColor = colorScheme.onSurfaceVariant
                    )
                ) {
                    if (isPrinting) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Печать...")
                        }
                    } else {
                        Text("🖨️ Пробная печать")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Кнопка сохранения конфигурации
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = colorScheme.primary.copy(alpha = 0.1f)
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "Сохранение конфигурации:",
                    style = MaterialTheme.typography.titleMedium,
                    color = colorScheme.primary
                )

                Text(
                    text = "Сохраняет текущие параметры в энергонезависимую память принтера.\n" +
                            "После перезагрузки принтер восстановит эти настройки.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurface,
                    modifier = Modifier.padding(vertical = 4.dp)
                )

                Button(
                    onClick = onSaveConfigClick,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = isConnected && !isSavingConfig && !isApplyingConfig && !isPrinting &&
                            offsetXError == null && offsetYError == null &&
                            darknessError == null && tearOffError == null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.primary,
                        contentColor = colorScheme.onPrimary,
                        disabledContainerColor = colorScheme.surfaceVariant,
                        disabledContentColor = colorScheme.onSurfaceVariant
                    )
                ) {
                    if (isSavingConfig) {
                        Row(
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Сохранение...")
                        }
                    } else {
                        Text("💾 Сохранить конфигурацию")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Информационное сообщение
        if (isConnected) {
            Text(
                text = "Параметры автоматически читаются при подключении\n" +
                        "и обновляются после применения",
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
        }

        // Сообщение о блокировке во время операций
        if (isApplyingConfig || isSavingConfig || isPrinting) {
            Text(
                text = "Выполняется операция... Пожалуйста, подождите",
                style = MaterialTheme.typography.bodySmall,
                color = colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
        }
    }
}