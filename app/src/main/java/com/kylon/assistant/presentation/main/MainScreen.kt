package com.kylon.assistant.presentation.main

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kylon.assistant.RimoRuntime
import com.kylon.assistant.data.remote.rotator.KeyProvider
import com.kylon.assistant.presentation.theme.RimoAccent
import com.kylon.assistant.presentation.theme.RimoBackground
import com.kylon.assistant.presentation.theme.RimoCard
import com.kylon.assistant.presentation.theme.RimoCorner
import com.kylon.assistant.presentation.theme.RimoOnAccent
import com.kylon.assistant.presentation.theme.RimoSuccess
import com.kylon.assistant.presentation.theme.RimoText
import com.kylon.assistant.presentation.theme.RimoWarning

data class ChatMessage(
    val text: String,
    val fromUser: Boolean,
    val id: Long = System.nanoTime()
)

@Composable
fun MainScreen(
    messages: List<ChatMessage>,
    isLoading: Boolean,
    savedKeysText: String,
    savedKeyCount: Int,
    overlayGranted: Boolean,
    micGranted: Boolean,
    wakeEnabled: Boolean,
    ttsEnabled: Boolean,
    isListening: Boolean,
    onSend: (String) -> Unit,
    onSaveKeys: (String) -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestMic: () -> Unit,
    onToggleWake: () -> Unit,
    onToggleTts: () -> Unit,
    onMic: () -> Unit
) {
    val selectedProvider = RimoRuntime.selectedProvider
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var keysInput by rememberSaveable(selectedProvider, savedKeysText) { mutableStateOf(savedKeysText) }
    var modelInput by rememberSaveable(selectedProvider, RimoRuntime.modelInputText) {
        mutableStateOf(RimoRuntime.modelInputText)
    }
    var baseUrlInput by rememberSaveable(selectedProvider, RimoRuntime.customBaseUrlText) {
        mutableStateOf(RimoRuntime.customBaseUrlText)
    }
    var contactName by rememberSaveable { mutableStateOf("") }
    var contactPhone by rememberSaveable { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val voice = RimoRuntime.voice

    val arrowRotation by animateFloatAsState(
        targetValue = if (settingsOpen) 180f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "arrow"
    )

    LaunchedEffect(messages.size, isLoading) {
        val count = messages.size + if (isLoading) 1 else 0
        if (count > 0) listState.animateScrollToItem(count - 1)
    }

    fun submit() {
        val t = input.trim()
        if (t.isNotEmpty() && !isLoading) {
            onSend(t)
            input = ""
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RimoBackground)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "리모",
                color = RimoText,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            if (RimoRuntime.activeRouteBadge.isNotEmpty()) {
                Spacer(Modifier.size(8.dp))
                Surface(
                    color = RimoCard,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text(
                        text = RimoRuntime.activeRouteBadge,
                        color = RimoAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { settingsOpen = !settingsOpen }) {
                Text("설정 ", color = RimoAccent)
                Text("▾", color = RimoAccent, modifier = Modifier.rotate(arrowRotation))
            }
        }

        AnimatedVisibility(
            visible = settingsOpen,
            enter = expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioLowBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            ) + fadeIn(tween(200)),
            exit = shrinkVertically(animationSpec = tween(220)) + fadeOut(tween(150))
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                shape = RoundedCornerShape(RimoCorner),
                colors = CardDefaults.cardColors(containerColor = RimoCard, contentColor = RimoText)
            ) {
                Column(
                    modifier = Modifier
                        .heightIn(max = 540.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                ) {
                    Text("AI 제공자 및 API 키", fontWeight = FontWeight.Bold, color = RimoText)
                    Spacer(Modifier.height(6.dp))

                    ProviderChipRow(
                        selected = selectedProvider,
                        showKeyDot = true,
                        onSelect = { RimoRuntime.selectProvider(it) }
                    )

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = modelInput,
                            onValueChange = { modelInput = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            placeholder = {
                                Text(
                                    text = selectedProvider.defaultModel.ifEmpty { "모델명 입력 (예: gpt-4o-mini)" },
                                    fontSize = 12.sp,
                                    color = RimoText.copy(alpha = 0.5f)
                                )
                            },
                            shape = RoundedCornerShape(RimoCorner),
                            colors = fieldColors()
                        )
                        if (selectedProvider.defaultModel.isNotEmpty() && modelInput != selectedProvider.defaultModel) {
                            Spacer(Modifier.size(6.dp))
                            TextButton(onClick = { modelInput = selectedProvider.defaultModel }) {
                                Text("기본모델", color = RimoAccent, fontSize = 12.sp)
                            }
                        }
                    }

                    if (selectedProvider == KeyProvider.CUSTOM) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = baseUrlInput,
                            onValueChange = { baseUrlInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = {
                                Text(
                                    text = "서버 주소 (예: https://api.deepseek.com/v1)",
                                    fontSize = 12.sp,
                                    color = RimoText.copy(alpha = 0.5f)
                                )
                            },
                            shape = RoundedCornerShape(RimoCorner),
                            colors = fieldColors()
                        )
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "${selectedProvider.displayName} API 키 (여러 개는 줄바꿈 또는 쉼표로 구분)",
                        fontSize = 12.sp,
                        color = RimoText.copy(alpha = 0.8f)
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = keysInput,
                        onValueChange = { keysInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        placeholder = {
                            Text(
                                text = selectedProvider.keyPlaceholder,
                                fontSize = 12.sp,
                                color = RimoText.copy(alpha = 0.45f)
                            )
                        },
                        shape = RoundedCornerShape(RimoCorner),
                        colors = fieldColors()
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SquishyButton(onClick = {
                            RimoRuntime.saveAiSettings(keysInput, modelInput, baseUrlInput)
                        }) {
                            Text("저장")
                        }
                        Spacer(Modifier.size(12.dp))
                        Text(
                            text = if (savedKeyCount > 0) "${selectedProvider.displayName} 키 ${savedKeyCount}개 저장됨"
                            else "저장된 키 없음",
                            color = if (savedKeyCount > 0) RimoSuccess else RimoWarning,
                            fontSize = 13.sp
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    ToggleRow(
                        title = "작업 복잡도별 자동 전환",
                        checked = RimoRuntime.autoRouteEnabled,
                        onToggle = { RimoRuntime.updateAutoRouteEnabled(!RimoRuntime.autoRouteEnabled) }
                    )

                    if (RimoRuntime.autoRouteEnabled) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "빠른 응답 (일상 · 문자/카톡 · 길 안내)",
                            fontSize = 12.sp,
                            color = RimoText.copy(alpha = 0.8f)
                        )
                        Spacer(Modifier.height(4.dp))
                        ProviderChipRow(
                            selected = RimoRuntime.fastProvider,
                            showKeyDot = true,
                            onSelect = { RimoRuntime.updateFastProvider(it) }
                        )

                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "복잡한 작업 (분석 · 비교 · 요약 · 작성 · 코딩)",
                            fontSize = 12.sp,
                            color = RimoText.copy(alpha = 0.8f)
                        )
                        Spacer(Modifier.height(4.dp))
                        ProviderChipRow(
                            selected = RimoRuntime.complexProvider,
                            showKeyDot = true,
                            onSelect = { RimoRuntime.updateComplexProvider(it) }
                        )

                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "키가 비어 있거나 한도 초과 시 다른 슬롯으로 자동 우회합니다.",
                            fontSize = 11.sp,
                            color = RimoText.copy(alpha = 0.65f)
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    PermissionRow("다른 앱 위에 표시 허용", overlayGranted, onRequestOverlay)
                    PermissionRow("마이크 허용", micGranted, onRequestMic)
                    ToggleRow("호출 대기 (리모야)", wakeEnabled, onToggleWake)
                    ToggleRow("음성 응답", ttsEnabled, onToggleTts)

                    SectionDivider()

                    // 내 목소리 누적 학습 섹션
                    Text("내 목소리 학습 ('리모야' 호출 인식)", fontWeight = FontWeight.Bold, color = RimoText)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (voice.isEnrolling) voice.enrollStatus else voice.voiceProfileSummary,
                        fontSize = 12.sp,
                        color = if (voice.isEnrolling) RimoAccent
                        else if (voice.isVoiceTrained) RimoSuccess
                        else RimoText.copy(alpha = 0.75f)
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (voice.isEnrolling) {
                            OutlinedButton(
                                onClick = { RimoRuntime.stopMyVoiceEnroll() },
                                shape = RoundedCornerShape(RimoCorner)
                            ) {
                                Text("중지 (지금까지 저장)", color = RimoText, fontSize = 12.sp)
                            }
                        } else {
                            SquishyButton(onClick = { RimoRuntime.enrollMyVoice(5) }) {
                                Text(if (voice.enrolledCount == 0) "목소리 학습 (+5회)" else "추가 학습 (+5회)")
                            }
                            Spacer(Modifier.size(6.dp))
                            OutlinedButton(
                                onClick = { RimoRuntime.enrollMyVoice(10) },
                                shape = RoundedCornerShape(RimoCorner)
                            ) {
                                Text("+10회", color = RimoText, fontSize = 12.sp)
                            }
                            if (voice.isVoiceTrained) {
                                Spacer(Modifier.size(6.dp))
                                TextButton(onClick = { RimoRuntime.clearMyVoice() }) {
                                    Text("초기화", color = RimoWarning, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    SectionDivider()

                    // 연락처 빠른 등록 섹션
                    Text("연락처 등록 (문자·카톡 발송용)", fontWeight = FontWeight.Bold, color = RimoText)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "음성으로도 '홍길동 번호 010-1234-5678 저장해줘'라고 말할 수 있습니다.",
                        fontSize = 11.sp,
                        color = RimoText.copy(alpha = 0.7f)
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = contactName,
                            onValueChange = { contactName = it },
                            modifier = Modifier.weight(0.9f),
                            placeholder = { Text("이름", fontSize = 12.sp, color = RimoText.copy(alpha = 0.5f)) },
                            singleLine = true,
                            shape = RoundedCornerShape(RimoCorner),
                            colors = fieldColors()
                        )
                        Spacer(Modifier.size(6.dp))
                        OutlinedTextField(
                            value = contactPhone,
                            onValueChange = { contactPhone = it },
                            modifier = Modifier.weight(1.3f),
                            placeholder = { Text("010-0000-0000", fontSize = 12.sp, color = RimoText.copy(alpha = 0.5f)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            shape = RoundedCornerShape(RimoCorner),
                            colors = fieldColors()
                        )
                        Spacer(Modifier.size(6.dp))
                        SquishyButton(
                            onClick = {
                                RimoRuntime.registerContact(contactName, contactPhone)
                                contactName = ""
                                contactPhone = ""
                            },
                            enabled = contactName.isNotBlank() && contactPhone.isNotBlank()
                        ) {
                            Text("등록")
                        }
                    }
                    if (RimoRuntime.savedContacts.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "등록됨: " + RimoRuntime.savedContacts.take(5).joinToString(", ") { "${it.name}(${it.phone})" },
                            fontSize = 12.sp,
                            color = RimoSuccess
                        )
                    }
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                Box(modifier = Modifier.animateItem()) {
                    SquishyBubble(msg)
                }
            }
            if (isLoading) {
                item(key = "loading") {
                    TypingBubble()
                }
            }
        }

        RimoRuntime.pendingMessage?.let { p ->
            MessageConfirmCard(
                message = p,
                onSend = { RimoRuntime.answerPending(p.id, true) },
                onCancel = { RimoRuntime.answerPending(p.id, false) }
            )
            Spacer(Modifier.height(6.dp))
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SquishyButton(onClick = onMic) {
                Text(if (isListening) "듣는 중" else "음성")
            }
            Spacer(Modifier.size(8.dp))
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("리모에게 요청", color = RimoText.copy(alpha = 0.5f)) },
                maxLines = 4,
                shape = RoundedCornerShape(RimoCorner),
                colors = fieldColors(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() })
            )
            Spacer(Modifier.size(8.dp))
            SquishyButton(
                onClick = { submit() },
                enabled = input.isNotBlank() && !isLoading
            ) {
                Text("전송")
            }
        }
    }
}

@Composable
private fun ProviderChipRow(
    selected: KeyProvider,
    showKeyDot: Boolean,
    onSelect: (KeyProvider) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        KeyProvider.entries.forEach { provider ->
            val isSelected = provider == selected
            val hasKey = showKeyDot && RimoRuntime.hasKeysFor(provider)
            val label = if (hasKey) "${provider.displayName} ✓" else provider.displayName
            if (isSelected) {
                Button(
                    onClick = { onSelect(provider) },
                    shape = RoundedCornerShape(RimoCorner),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RimoAccent,
                        contentColor = RimoOnAccent
                    )
                ) {
                    Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelect(provider) },
                    shape = RoundedCornerShape(RimoCorner),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(label, fontSize = 12.sp, color = RimoText)
                }
            }
        }
    }
}

@Composable
private fun SectionDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .height(1.dp)
            .background(RimoAccent.copy(alpha = 0.25f))
    )
}

@Composable
private fun PermissionRow(title: String, granted: Boolean, onRequest: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(
            onClick = onRequest,
            enabled = !granted,
            shape = RoundedCornerShape(RimoCorner)
        ) { Text(title, color = RimoText) }
        Spacer(Modifier.size(12.dp))
        Text(
            text = if (granted) "허용됨" else "미허용",
            color = if (granted) RimoSuccess else RimoWarning,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = RimoText, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = { onToggle() })
    }
}

@Composable
private fun SquishyBubble(message: ChatMessage) {
    val user = message.fromUser
    var appeared by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(message.id) { appeared = true }

    val bubbleScale by animateFloatAsState(
        targetValue = if (appeared) 1f else 0.78f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioLowBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "bubbleScale"
    )
    val bubbleAlpha by animateFloatAsState(
        targetValue = if (appeared) 1f else 0f,
        animationSpec = tween(180),
        label = "bubbleAlpha"
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = bubbleScale
                scaleY = bubbleScale
                alpha = bubbleAlpha
                transformOrigin = TransformOrigin(if (user) 1f else 0f, 1f)
            },
        contentAlignment = if (user) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Surface(
            color = if (user) RimoAccent else RimoCard,
            contentColor = if (user) RimoOnAccent else RimoText,
            shape = RoundedCornerShape(
                topStart = RimoCorner,
                topEnd = RimoCorner,
                bottomStart = if (user) RimoCorner else 6.dp,
                bottomEnd = if (user) 6.dp else RimoCorner
            ),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Text(
                text = message.text,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}

@Composable
private fun TypingBubble() {
    val transition = rememberInfiniteTransition(label = "typing")
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
        Surface(
            color = RimoCard,
            shape = RoundedCornerShape(
                topStart = RimoCorner,
                topEnd = RimoCorner,
                bottomStart = 6.dp,
                bottomEnd = RimoCorner
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(3) { idx ->
                    val dotScale by transition.animateFloat(
                        initialValue = 0.65f,
                        targetValue = 1.2f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(
                                durationMillis = 480,
                                delayMillis = idx * 140,
                                easing = FastOutSlowInEasing
                            ),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "dot$idx"
                    )
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .scale(dotScale)
                            .clip(CircleShape)
                            .background(RimoAccent)
                    )
                }
            }
        }
    }
}

@Composable
private fun SquishyButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.90f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "btnPress"
    )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = Modifier.scale(scale),
        shape = RoundedCornerShape(RimoCorner),
        colors = ButtonDefaults.buttonColors(
            containerColor = RimoAccent,
            contentColor = RimoOnAccent,
            disabledContainerColor = RimoCard,
            disabledContentColor = RimoText.copy(alpha = 0.4f)
        )
    ) { content() }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = RimoText,
    unfocusedTextColor = RimoText,
    focusedBorderColor = RimoAccent,
    unfocusedBorderColor = RimoAccent.copy(alpha = 0.5f),
    focusedContainerColor = RimoCard,
    unfocusedContainerColor = RimoCard,
    cursorColor = RimoAccent
)
