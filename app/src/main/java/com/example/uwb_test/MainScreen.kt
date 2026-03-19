package com.example.uwb_test

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

// ─── Color palette ───
private val DarkBg = Color(0xFF0D1117)
private val CardBg = Color(0xFF161B22)
private val AccentCyan = Color(0xFF00D4FF)
private val AccentGreen = Color(0xFF39D353)
private val AccentPurple = Color(0xFF8B5CF6)
private val TextPrimary = Color(0xFFE6EDF3)
private val TextSecondary = Color(0xFF8B949E)
private val RadarGreen = Color(0xFF00FF88)

@Composable
fun MainScreen(manager: UwbRangingManager) {
    val uwbState by manager.state.collectAsState()

    Surface(modifier = Modifier.fillMaxSize(), color = DarkBg) {
        when (uwbState) {
            is UwbState.Idle -> RoleSelectionScreen(
                onController = { manager.startAsController() },
                onControlee = { manager.startAsControlee() }
            )
            is UwbState.NotSupported -> StatusScreen(
                emoji = "📡", title = "UWB não suportado",
                message = "Este dispositivo não possui hardware UWB.\nPixel 6 Pro+, Galaxy S21 Ultra+ ou similar.",
                buttonText = "Voltar", onButton = { manager.stop() }
            )
            is UwbState.Searching -> SearchingScreen(onCancel = { manager.stop() })
            is UwbState.Connecting -> StatusScreen(
                emoji = "🔗", title = "Conectando...",
                message = (uwbState as UwbState.Connecting).message,
                buttonText = "Cancelar", onButton = { manager.stop() }
            )
            is UwbState.Ranging -> RangingScreen(
                data = (uwbState as UwbState.Ranging).data,
                onStop = { manager.stop() }
            )
            is UwbState.Error -> StatusScreen(
                emoji = "⚠️", title = "Erro",
                message = (uwbState as UwbState.Error).message,
                buttonText = "Voltar", onButton = { manager.stop() }
            )
            is UwbState.Disconnected -> StatusScreen(
                emoji = "🔌", title = "Desconectado",
                message = "O dispositivo parceiro se desconectou.",
                buttonText = "Voltar", onButton = { manager.stop() }
            )
        }
    }
}

// ─── Role Selection ───
@Composable
private fun RoleSelectionScreen(onController: () -> Unit, onControlee: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("UWB Ranging", fontSize = 32.sp, fontWeight = FontWeight.Bold, color = AccentCyan)
        Spacer(Modifier.height(8.dp))
        Text("Encontre dispositivos próximos", fontSize = 16.sp, color = TextSecondary)
        Spacer(Modifier.height(48.dp))

        // Radar icon
        Box(
            modifier = Modifier
                .size(120.dp)
                .background(
                    brush = Brush.radialGradient(
                        colors = listOf(AccentCyan.copy(alpha = 0.2f), Color.Transparent)
                    ),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(80.dp)) {
                val center = Offset(size.width / 2, size.height / 2)
                for (i in 1..3) {
                    drawCircle(
                        AccentCyan.copy(alpha = 0.3f / i),
                        size.width / 2 * i / 3, center, style = Stroke(2f)
                    )
                }
                drawLine(AccentCyan.copy(0.3f), Offset(center.x, 0f), Offset(center.x, size.height), 1f)
                drawLine(AccentCyan.copy(0.3f), Offset(0f, center.y), Offset(size.width, center.y), 1f)
            }
        }

        Spacer(Modifier.height(48.dp))

        Button(
            onClick = onController,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = AccentCyan)
        ) {
            Text("Controller", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = DarkBg)
        }
        Spacer(Modifier.height(8.dp))
        Text("Inicia a sessão e aguarda conexão", fontSize = 12.sp, color = TextSecondary)

        Spacer(Modifier.height(24.dp))

        OutlinedButton(
            onClick = onControlee,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentPurple)
        ) {
            Text("Controlee", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(8.dp))
        Text("Busca um Controller próximo", fontSize = 12.sp, color = TextSecondary)
    }
}

// ─── Searching with animated radar ───
@Composable
private fun SearchingScreen(onCancel: () -> Unit) {
    val infiniteTransition = rememberInfiniteTransition(label = "radar")
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(2000, easing = LinearEasing), RepeatMode.Restart),
        label = "sweep"
    )
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.3f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1000), RepeatMode.Reverse),
        label = "pulse"
    )

    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(modifier = Modifier.size(200.dp), contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2, size.height / 2)
                val maxR = min(size.width, size.height) / 2 * 0.9f

                for (i in 1..3) {
                    drawCircle(
                        RadarGreen.copy(alpha = 0.1f), maxR * i / 3, center, style = Stroke(1.5f)
                    )
                }
                drawLine(RadarGreen.copy(0.1f), Offset(center.x, center.y - maxR), Offset(center.x, center.y + maxR), 1f)
                drawLine(RadarGreen.copy(0.1f), Offset(center.x - maxR, center.y), Offset(center.x + maxR, center.y), 1f)

                // Sweep line
                rotate(sweepAngle, center) {
                    drawLine(
                        Brush.linearGradient(
                            listOf(RadarGreen.copy(alpha = 0.8f), RadarGreen.copy(alpha = 0f)),
                            start = center,
                            end = Offset(center.x, center.y - maxR)
                        ),
                        center, Offset(center.x, center.y - maxR),
                        strokeWidth = 3f, cap = StrokeCap.Round
                    )
                }

                drawCircle(RadarGreen.copy(alpha = pulse * 0.5f), 8f, center)
                drawCircle(RadarGreen, 4f, center)
            }
        }

        Spacer(Modifier.height(32.dp))
        Text("Procurando...", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        Spacer(Modifier.height(8.dp))
        Text("Buscando dispositivo UWB via Bluetooth", fontSize = 14.sp, color = TextSecondary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(32.dp))

        OutlinedButton(
            onClick = onCancel,
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary)
        ) {
            Text("Cancelar")
        }
    }
}

// ─── Ranging Screen with Radar ───
@Composable
private fun RangingScreen(data: RangingData, onStop: () -> Unit) {
    val animAzimuth = remember { Animatable(0f) }
    val animDist = remember { Animatable(0f) }

    LaunchedEffect(data.azimuthDegrees) {
        animAzimuth.animateTo(data.azimuthDegrees, spring(stiffness = Spring.StiffnessLow))
    }
    LaunchedEffect(data.distanceMeters) {
        animDist.animateTo(data.distanceMeters, spring(stiffness = Spring.StiffnessLow))
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(32.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(AccentGreen, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text("Ranging ativo", fontSize = 14.sp, color = AccentGreen)
        }

        Spacer(Modifier.height(24.dp))

        Text(
            String.format("%.2f", animDist.value),
            fontSize = 64.sp, fontWeight = FontWeight.Bold, color = TextPrimary
        )
        Text("metros", fontSize = 18.sp, color = TextSecondary)

        Spacer(Modifier.height(24.dp))

        // Radar
        Box(
            modifier = Modifier.fillMaxWidth().aspectRatio(1f).padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width / 2
                val cy = size.height / 2
                val maxR = min(cx, cy) * 0.9f

                for (i in 1..4) {
                    drawCircle(RadarGreen.copy(0.08f), maxR * i / 4, Offset(cx, cy), style = Stroke(1.5f))
                }
                drawLine(RadarGreen.copy(0.15f), Offset(cx, cy - maxR), Offset(cx, cy + maxR), 1f)
                drawLine(RadarGreen.copy(0.15f), Offset(cx - maxR, cy), Offset(cx + maxR, cy), 1f)

                drawCircle(AccentCyan, 6f, Offset(cx, cy))

                val normDist = (animDist.value / 10f).coerceIn(0f, 1f)
                val rad = Math.toRadians(animAzimuth.value.toDouble() - 90.0)
                val tx = cx + (normDist * maxR * cos(rad)).toFloat()
                val ty = cy + (normDist * maxR * sin(rad)).toFloat()

                drawCircle(RadarGreen.copy(0.3f), 24f, Offset(tx, ty))
                drawCircle(RadarGreen.copy(0.6f), 14f, Offset(tx, ty))
                drawCircle(RadarGreen, 8f, Offset(tx, ty))
                drawLine(RadarGreen.copy(0.4f), Offset(cx, cy), Offset(tx, ty), 2f, cap = StrokeCap.Round)
            }

            Text("N", color = RadarGreen.copy(0.5f), fontSize = 12.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp))
            Text("S", color = RadarGreen.copy(0.5f), fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp))
            Text("E", color = RadarGreen.copy(0.5f), fontSize = 12.sp,
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp))
            Text("W", color = RadarGreen.copy(0.5f), fontSize = 12.sp,
                modifier = Modifier.align(Alignment.CenterStart).padding(start = 4.dp))
        }

        Spacer(Modifier.height(16.dp))

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InfoCard("Azimuth", String.format("%.1f°", data.azimuthDegrees), Modifier.weight(1f))
            InfoCard("Elevação", String.format("%.1f°", data.elevationDegrees), Modifier.weight(1f))
        }

        Spacer(Modifier.weight(1f))

        Button(
            onClick = onStop,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF4444))
        ) {
            Text("Parar", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun InfoCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = CardBg), shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontSize = 12.sp, color = TextSecondary)
            Spacer(Modifier.height(4.dp))
            Text(value, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        }
    }
}

// ─── Generic status screen ───
@Composable
private fun StatusScreen(emoji: String, title: String, message: String, buttonText: String, onButton: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(emoji, fontSize = 48.sp)
        Spacer(Modifier.height(16.dp))
        Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        Spacer(Modifier.height(12.dp))
        Text(message, fontSize = 14.sp, color = TextSecondary, textAlign = TextAlign.Center, lineHeight = 22.sp)
        Spacer(Modifier.height(32.dp))
        Button(onClick = onButton, shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = AccentCyan)) {
            Text(buttonText, color = DarkBg, fontWeight = FontWeight.SemiBold)
        }
    }
}
