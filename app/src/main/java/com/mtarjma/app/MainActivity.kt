package com.mtarjma.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    private val enabled = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        Engine.prefetch()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF6C4DFF))) { Home() }
        }
    }

    override fun onResume() {
        super.onResume()
        enabled.value = serviceOn()
        Engine.prefetch()
    }

    private fun serviceOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.contains("$packageName/") && s.contains("TranslateService")
    }

    @Composable
    private fun Home() {
        val p by Engine.progress.collectAsState()
        val online by Engine.online.collectAsState()
        val on by enabled
        val ready = p.first == p.second
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Mترجمه", fontSize = 38.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Text("ترجمة فورية لأي نص على الشاشة، تظهر مكان النص الأصلي بنفس الشكل والحجم.")
            Step("١. ملفات اللغة", if (ready) "جاهزة ✓ (لا يُنزّل أي شيء آخر)" else "جاري التنزيل ${p.first}/${p.second}") {
                LinearProgressIndicator(progress = { p.first / p.second.toFloat() }, modifier = Modifier.fillMaxWidth())
                if (!ready) TextButton(onClick = { Engine.prefetch() }) { Text("إعادة المحاولة") }
            }
            Step("٢. تفعيل الخدمة", if (on) "شغّالة ✓" else "غير مفعّلة") {
                Button(onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, modifier = Modifier.fillMaxWidth()) {
                    Text("افتح إعدادات إمكانية الوصول")
                }
                TextButton(onClick = {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }) { Text("الخيار رمادي؟ اسمح بالإعدادات المقيّدة") }
            }
            Step("٣. الترجمة عبر الإنترنت", if (online) "شغّالة (أدق)" else "مطفأة (على الجهاز فقط)") {
                Switch(checked = online, onCheckedChange = { Engine.setOnline(it) })
                Text("تعتمد على Google Translate وترسل النص الظاهر إليه. لو أطفأتها أو ما في نت تشتغل الترجمة على الجهاز بجودة أقل.")
            }
            Text("بعد التفعيل تظهر نقطة صغيرة على حافة الشاشة. اضغطها لتشغيل الترجمة وأعد الضغط لإيقافها. حلقة بيضاء داخلها تعني أنها تترجم الآن.")
        }
    }

    @Composable
    private fun Step(title: String, status: String, content: @Composable ColumnScope.() -> Unit) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, fontWeight = FontWeight.Bold)
                Text(status)
                content()
            }
        }
    }
}
