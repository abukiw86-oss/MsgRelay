package com.abuki.msgrelay.presentation.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abuki.msgrelay.R
import com.abuki.msgrelay.core.commands.CommandPoller
import com.abuki.msgrelay.core.preferences.PreferencesManager
import com.abuki.msgrelay.core.relay.RelayMode
import com.abuki.msgrelay.core.security.Vault
import com.abuki.msgrelay.core.server.ServerApiClient
import com.abuki.msgrelay.core.server.ServerException
import com.abuki.msgrelay.core.telegram.TelegramApiClient
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class PairingStep { CHOOSE, SHARED, TOKEN, CODE }

/**
 * Dual-mode pairing:
 *
 *  CHOOSE -> pick how to connect.
 *
 *  SHARED (primary): open the community bot, send /start, paste the 6-digit
 *      code it replies with. The validation server exchanges the code for a
 *      device token - no BotFather, no token handling for the user.
 *
 *  TOKEN -> CODE (advanced): the user's OWN bot token, validated with getMe,
 *      then confirmed by sending "/start <code>" - fully serverless.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(onPairingSuccess: () -> Unit) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val prefs = remember { PreferencesManager.getInstance(context) }
    val vault = remember { Vault.getInstance(context) }

    var step by rememberSaveable { mutableStateOf(PairingStep.CHOOSE) }
    var botToken by rememberSaveable { mutableStateOf("") }
    var botUsername by rememberSaveable { mutableStateOf("") }
    var pairingCode by rememberSaveable { mutableStateOf(prefs.pairingCode?.takeIf { it.length == 6 } ?: "") }

    var isBusy by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var tokenVisible by remember { mutableStateOf(false) }
    var waitingForStart by remember { mutableStateOf(false) }
    var codeInvalidated by remember { mutableStateOf(false) }

    // -- Shared-bot step state ------------------------------------------------
    var sharedCode by rememberSaveable { mutableStateOf("") }
    var serverUrl by rememberSaveable { mutableStateOf(prefs.serverUrl) }
    var sharedBotUsername by rememberSaveable { mutableStateOf("") }
    var sharedBotUrl by rememberSaveable { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }

    // Fetch the community bot's @username so we can deep-link to it.
    LaunchedEffect(step) {
        if (step != PairingStep.SHARED) return@LaunchedEffect
        ServerApiClient.fetchConfig(prefs.serverUrl).fold(
            onSuccess = { config ->
                sharedBotUsername = config.botUsername ?: ""
                sharedBotUrl = config.botUrl ?: ""
            },
            onFailure = {
                // Non-fatal: the user can still paste the code; the open-bot
                // button falls back to the generic Telegram app link.
                sharedBotUsername = ""
                sharedBotUrl = ""
            }
        )
    }

    // -- Shared-bot pairing: exchange code for a device token ----------------
    fun submitSharedPairing() {
        focusManager.clearFocus()
        val code = sharedCode.trim()
        if (code.length < 4) {
            errorMessage = "Enter the 6-digit code the bot sent you."
            return
        }

        prefs.serverUrl = serverUrl
        isBusy = true
        errorMessage = null
        scope.launch {
            ServerApiClient.pair(prefs.serverUrl, code, prefs.deviceName).fold(
                onSuccess = { success ->
                    vault.saveSharedBinding(success.deviceToken)
                    prefs.saveTelegramUser(success.firstName, success.username)
                    prefs.clearPairingCode()
                    isBusy = false
                    onPairingSuccess()
                },
                onFailure = { error ->
                    isBusy = false
                    errorMessage = when (error) {
                        is ServerException.Rejected ->
                            error.message ?: "That code isn't valid. Send /start in the bot for a fresh one."
                        is ServerException.RateLimited ->
                            "Too many attempts. Wait a moment and try again."
                        else ->
                            error.message ?: "Could not reach the relay server. Check the URL below."
                    }
                }
            )
        }
    }

    // -- Own-bot step 1: validate the pasted token against Telegram ----------
    fun validateToken() {
        focusManager.clearFocus()
        val token = botToken.trim()
        if (token.isBlank()) {
            errorMessage = "Please paste your bot token."
            return
        }

        isBusy = true
        errorMessage = null
        scope.launch {
            TelegramApiClient.getMe(token).fold(
                onSuccess = { identity ->
                    botUsername = identity.username ?: ""
                    pairingCode = prefs.startPairing()
                    waitingForStart = false
                    codeInvalidated = false
                    step = PairingStep.CODE
                    isBusy = false
                },
                onFailure = { error ->
                    isBusy = false
                    errorMessage = when (error) {
                        is com.abuki.msgrelay.core.telegram.TelegramException.Unauthorized ->
                            "That token was rejected by Telegram. Check that you copied the full bot token."
                        else -> error.message ?: "Could not reach Telegram. Check your connection."
                    }
                }
            )
        }
    }

    // -- Own-bot step 2: long-poll until "/start <code>" arrives --------------
    LaunchedEffect(step) {
        if (step != PairingStep.CODE || botToken.isBlank()) return@LaunchedEffect

        while (isActive) {
            if (!prefs.pairingCodeIsValid) {
                codeInvalidated = true
                return@LaunchedEffect
            }
            waitingForStart = true

            val outcome = CommandPoller.pollOnce(context, botToken.trim(), timeoutSeconds = 25)
            if (outcome.bound || vault.isBound) {
                prefs.clearPairingCode()
                onPairingSuccess()
                return@LaunchedEffect
            }

            if (!prefs.pairingCodeIsValid) {
                codeInvalidated = true
                return@LaunchedEffect
            }
        }
    }

    fun resetToChooser() {
        prefs.clearPairingCode()
        errorMessage = null
        isBusy = false
        step = PairingStep.CHOOSE
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (step) {
                            PairingStep.CHOOSE -> "Connect Your Phone"
                            PairingStep.SHARED -> "Connect with Our Bot"
                            PairingStep.TOKEN -> "Link Your Bot"
                            PairingStep.CODE -> "Confirm Link"
                        },
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = "Logo",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(56.dp)
                    .padding(bottom = 8.dp)
            )

            Text(
                text = "MsgRelay",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            Text(
                text = when (step) {
                    PairingStep.CHOOSE -> "Pick how you'd like to connect."
                    PairingStep.SHARED -> "No bot setup needed - just paste a code."
                    PairingStep.TOKEN, PairingStep.CODE ->
                        "Your own bot. Your own chat. No server in between."
                },
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp, bottom = 24.dp)
            )

            when (step) {
                PairingStep.CHOOSE -> ChooseStep(
                    onSharedChosen = {
                        errorMessage = null
                        step = PairingStep.SHARED
                    },
                    onOwnBotChosen = {
                        errorMessage = null
                        step = PairingStep.TOKEN
                    }
                )

                PairingStep.SHARED -> SharedStep(
                    code = sharedCode,
                    onCodeChange = { sharedCode = it },
                    botUsername = sharedBotUsername,
                    botUrl = sharedBotUrl,
                    serverUrl = serverUrl,
                    onServerUrlChange = { serverUrl = it },
                    showAdvanced = showAdvanced,
                    onToggleAdvanced = { showAdvanced = !showAdvanced },
                    isBusy = isBusy,
                    errorMessage = errorMessage,
                    onOpenBot = {
                        val target = sharedBotUrl.ifBlank {
                            "https://t.me/${sharedBotUsername.ifBlank { "bot" }}"
                        }
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                        }
                    },
                    onSubmit = {
                        focusManager.clearFocus()
                        submitSharedPairing()
                    },
                    onSwitchMode = ::resetToChooser
                )

                PairingStep.TOKEN -> TokenStep(
                    botToken = botToken,
                    onTokenChange = { botToken = it },
                    tokenVisible = tokenVisible,
                    onToggleVisibility = { tokenVisible = !tokenVisible },
                    isBusy = isBusy,
                    errorMessage = errorMessage,
                    onSubmit = {
                        focusManager.clearFocus()
                        validateToken()
                    },
                    onSwitchMode = ::resetToChooser
                )

                PairingStep.CODE -> CodeStep(
                    botUsername = botUsername,
                    pairingCode = if (pairingCode.isNotBlank()) pairingCode else prefs.pairingCode.orEmpty(),
                    waitingForStart = waitingForStart,
                    codeInvalidated = codeInvalidated,
                    onCopyCommand = { command ->
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("pairing command", command))
                    },
                    onNewCode = {
                        pairingCode = prefs.startPairing()
                        codeInvalidated = false
                        waitingForStart = false
                    },
                    onRestart = {
                        prefs.clearPairingCode()
                        pairingCode = ""
                        botToken = ""
                        errorMessage = null
                        waitingForStart = false
                        codeInvalidated = false
                        step = PairingStep.CHOOSE
                    }
                )
            }
        }
    }
}

// -- Step: choose a connection mode -------------------------------------------

@Composable
private fun ChooseStep(
    onSharedChosen: () -> Unit,
    onOwnBotChosen: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {

        // Primary: shared bot (recommended).
        Card(
            onClick = onSharedChosen,
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Group,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "Connect with our bot",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    SuggestionChip(
                        onClick = {},
                        label = { Text("Recommended", fontSize = 11.sp) }
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Open our Telegram bot, send /start, and paste the code it gives you. " +
                        "No BotFather, no token, ready in ~30 seconds.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                )
            }
        }

        // Advanced: own bot token (serverless).
        Card(
            onClick = onOwnBotChosen,
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.SmartToy,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "Use my own bot",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Bring a bot you created with @BotFather. Messages go straight from " +
                        "your phone to Telegram - no server involved.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// -- Step: shared-bot code entry ----------------------------------------------

@Composable
private fun SharedStep(
    code: String,
    onCodeChange: (String) -> Unit,
    botUsername: String,
    botUrl: String,
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    showAdvanced: Boolean,
    onToggleAdvanced: () -> Unit,
    isBusy: Boolean,
    errorMessage: String?,
    onOpenBot: () -> Unit,
    onSubmit: () -> Unit,
    onSwitchMode: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {

        StepCard(
            icon = Icons.Default.Sms,
            title = "Step 1: Open the bot and send /start",
            subtitle = if (botUsername.isNotBlank())
                "Chat with @${botUsername} in Telegram and send /start. It will reply with a 6-digit code."
            else
                "Open our bot in Telegram and send /start. It will reply with a 6-digit code."
        ) {
            Button(
                onClick = onOpenBot,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(if (botUsername.isNotBlank()) "Open @${botUsername}" else "Open Bot in Telegram")
            }
        }

        StepCard(
            icon = Icons.Default.Pin,
            title = "Step 2: Paste the code here",
            subtitle = "Type the 6-digit code the bot sent you."
        ) {
            OutlinedTextField(
                value = code,
                onValueChange = { input ->
                    onCodeChange(input.filter { it.isDigit() }.take(6))
                },
                label = { Text("Pairing code") },
                placeholder = { Text("123456") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.NumberPassword,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                textStyle = LocalTextStyle.current.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 6.sp
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "⏳ Codes expire after 15 minutes - send /start again for a new one.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            errorMessage?.let {
                Spacer(modifier = Modifier.height(10.dp))
                ErrorCard(it)
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = onSubmit,
                enabled = !isBusy && code.length == 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.dp
                    )
                } else {
                    Text("Connect", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Advanced: relay server URL (only needed for non-default deployments).
        TextButton(onClick = onToggleAdvanced, modifier = Modifier.fillMaxWidth()) {
            Text(if (showAdvanced) "Hide server settings" else "Server settings")
        }

        if (showAdvanced) {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = onServerUrlChange,
                label = { Text("Relay server URL") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done
                ),
                textStyle = LocalTextStyle.current.copy(fontSize = 13.sp),
                modifier = Modifier.fillMaxWidth()
            )
        }

        TextButton(onClick = onSwitchMode, modifier = Modifier.fillMaxWidth()) {
            Text("← Choose a different way to connect")
        }
    }
}

// -- Step: own-bot token --------------------------------------------------------

@Composable
private fun TokenStep(
    botToken: String,
    onTokenChange: (String) -> Unit,
    tokenVisible: Boolean,
    onToggleVisibility: () -> Unit,
    isBusy: Boolean,
    errorMessage: String?,
    onSubmit: () -> Unit,
    onSwitchMode: () -> Unit
) {
    StepCard(
        icon = Icons.Default.SmartToy,
        title = "Step 1: Create & paste your bot token",
        subtitle = "Chat with @BotFather on Telegram, send /newbot, then copy the token it gives you."
    ) {
        OutlinedTextField(
            value = botToken,
            onValueChange = onTokenChange,
            label = { Text("Bot Token") },
            placeholder = { Text("123456789:AAH...") },
            singleLine = true,
            visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            trailingIcon = {
                IconButton(onClick = onToggleVisibility) {
                    Icon(
                        imageVector = if (tokenVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (tokenVisible) "Hide token" else "Show token"
                    )
                }
            },
            textStyle = LocalTextStyle.current.copy(
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(12.dp))

        val tokenContext = LocalContext.current
        OutlinedButton(
            onClick = {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/BotFather"))
                runCatching { tokenContext.startActivity(intent) }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Open @BotFather in Telegram")
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "🔒 Your token is encrypted on this device and never sent to any server except Telegram itself.",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        errorMessage?.let { error ->
            Spacer(modifier = Modifier.height(10.dp))
            ErrorCard(error)
        }

        Spacer(modifier = Modifier.height(16.dp))

        Button(
            onClick = onSubmit,
            enabled = !isBusy && botToken.isNotBlank(),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp
                )
            } else {
                Text("Validate & Continue", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        TextButton(onClick = onSwitchMode, modifier = Modifier.fillMaxWidth()) {
            Text("← Choose a different way to connect")
        }
    }
}

// -- Step: own-bot code confirmation --------------------------------------------

@Composable
private fun CodeStep(
    botUsername: String,
    pairingCode: String,
    waitingForStart: Boolean,
    codeInvalidated: Boolean,
    onCopyCommand: (String) -> Unit,
    onNewCode: () -> Unit,
    onRestart: () -> Unit
) {
    val context = LocalContext.current
    val command = "/start $pairingCode"

    // Pulsing "waiting" indicator
    val pulseTransition = rememberInfiniteTransition(label = "waiting_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "waiting_alpha"
    )

    StepCard(
        icon = Icons.Default.Pin,
        title = "Step 2: Send this command to your bot",
        subtitle = if (botUsername.isNotBlank()) "Open @${botUsername} in Telegram and send:" else "Open your bot in Telegram and send:"
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.primaryContainer)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = command,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center
            )
            IconButton(onClick = { onCopyCommand(command) }) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = "Copy command",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (botUsername.isNotBlank()) {
            Button(
                onClick = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/$botUsername"))
                    runCatching { context.startActivity(intent) }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Bot in Telegram")
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        if (codeInvalidated) {
            ErrorCard("This code expired or was invalidated. Generate a fresh one to continue.")
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onNewCode,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Generate New Code")
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .graphicsLayer { alpha = pulseAlpha }
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color(0xFF00C853))
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = if (waitingForStart) "Waiting for the command from Telegram…" else "Ready and polling for your command…",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "The phone confirms the link itself - the code proves you control both this phone and the chat.",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(14.dp))
        TextButton(onClick = onRestart, modifier = Modifier.fillMaxWidth()) {
            Text("Start over with a different token")
        }
    }
}

// -- Shared pieces ---------------------------------------------------------------

@Composable
private fun StepCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = subtitle,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(14.dp))
            content()
        }
    }
}

@Composable
private fun ErrorCard(message: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onErrorContainer,
                fontSize = 13.sp
            )
        }
    }
}
