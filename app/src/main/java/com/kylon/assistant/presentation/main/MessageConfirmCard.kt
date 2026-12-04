package com.kylon.assistant.presentation.main

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kylon.assistant.domain.action.PendingMessage
import com.kylon.assistant.presentation.theme.*

@Composable
fun MessageConfirmCard(message: PendingMessage, onSend: () -> Unit, onCancel: () -> Unit) {
    var shown by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(message.id) { shown = true }
    val scale by animateFloatAsState(
        if (shown) 1f else 0.8f,
        spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow),
        label = "confirm"
    )
    Card(
        modifier = Modifier.fillMaxWidth().scale(scale),
        shape = RoundedCornerShape(RimoCorner),
        colors = CardDefaults.cardColors(containerColor = RimoCard, contentColor = RimoText)
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).background(RimoAccent, CircleShape), Alignment.Center) {
                    Text(message.recipient.name.take(1), color = RimoOnAccent, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(message.recipient.name, fontWeight = FontWeight.Bold)
                    Text(message.recipient.phone)
                }
                Surface(color = RimoSuccess, contentColor = RimoOnAccent, shape = CircleShape) {
                    Text(message.channel.label, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
            Text(
                message.body.ifBlank { "(내용을 말씀해 주세요)" },
                Modifier.padding(vertical = 12.dp).heightIn(max = 120.dp).verticalScroll(rememberScrollState())
            )
            Row(Modifier.fillMaxWidth(), Arrangement.End) {
                TextButton(onClick = onCancel) { Text("취소") }
                Button(onClick = onSend, enabled = message.body.isNotBlank()) { Text("전송") }
            }
        }
    }
}