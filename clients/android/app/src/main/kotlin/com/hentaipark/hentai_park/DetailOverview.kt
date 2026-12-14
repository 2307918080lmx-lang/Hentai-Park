package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.platform.LocalConfiguration
import org.json.JSONObject
import uniffi.park_ffi.SourceImages

@Composable
internal fun DetailOverview(item: JSONObject, preview: JSONObject?, site: JSONObject, images: SourceImages?,
    prefs: ReaderPreferences, translating: Boolean, openSite: () -> Unit, origin: CoverOrigin? = null,
    actions: @Composable () -> Unit) {
    val phone = LocalConfiguration.current.smallestScreenWidthDp < 600
    val title=item.optString("title")
    val address=item.optString("cover").ifBlank { preview?.optString("cover").orEmpty() }
    val kind=site.optString("type")
    val aspect = item.optDouble("coverAspect", preview?.optDouble("coverAspect") ?: Double.NaN)
        .takeIf { it.isFinite() && it > 0 }?.toFloat() ?: if (kind == "video") 16f / 9f else .7f
    val metadata=buildList {
        item.optInt("pages").takeIf{it>0}?.let { add(prefs.tr("{count} 页", mapOf("count" to it.toString()))) }
        if (!phone) item.optString("workCode").takeIf(String::isNotBlank)?.let(::add)
        for(k in listOf("language","uploaded","size")) (item.opt(k) as? String)?.takeIf(String::isNotBlank)?.let(::add)
    }
    val info: @Composable ()->Unit = {
        Column(verticalArrangement=Arrangement.spacedBy(if(phone) 8.dp else 4.dp)) {
            val heading = if (phone) MaterialTheme.typography.titleLarge.copy(lineHeight=1.3.em) else MaterialTheme.typography.headlineSmall
            RemoteText(title,translating,prefs,heading.copy(fontFamily=FontFamily.Serif,fontWeight=FontWeight.SemiBold))
            val subtitle=item.optString("subtitle").ifBlank { preview?.optString("subtitle").orEmpty() }
            if(subtitle.isNotBlank() && subtitle!=title) RemoteText(subtitle,translating,prefs,MaterialTheme.typography.bodyMedium)
            val name=site.optString("name")
            if(name.isNotBlank()) TextButton(onClick = openSite, contentPadding = PaddingValues(0.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
                SiteMark(site.optString("key"),site,prefs,18.dp)
                Spacer(Modifier.width(6.dp))
                Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge)
                Icon(painterResource(R.drawable.settings_next), null, Modifier.size(18.dp))
            }
            val editions=item.optJSONArray("editions")?.let { rows ->
                (0 until rows.length()).mapNotNull { i -> when(val value=rows.opt(i)) {
                    is String -> value
                    is JSONObject -> value.optString("title").ifBlank { value.optString("version") }
                    else -> null
                } }.filter(String::isNotBlank)
            }.orEmpty()
            if(editions.isNotEmpty())Text(editions.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if(metadata.isNotEmpty())Text(metadata.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    val cover: @Composable (Modifier)->Unit = { modifier->
        val frame = modifier.aspectRatio(aspect).clip(MaterialTheme.shapes.small)
        if (address.isBlank()) CoverPlaceholder(kind, null, frame)
        else OnlinePicture(images,address,title,prefs,cover=true,
            sourceBlurred=item.optBoolean("coverBlurred") || preview?.optBoolean("coverBlurred") == true,
            modifier=frame,origin=origin)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available=maxWidth
        val scaledWidth=available/LocalDensity.current.fontScale
        val wide=scaledWidth>=700.dp
        val stacked=(!wide && aspect>1) || scaledWidth<300.dp
        val hasCover=kind!="novel"
        if(wide && hasCover) {
            Row(horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                cover(Modifier.width((available * if(aspect>1).36f else .24f).coerceIn(176.dp,if(aspect>1)420.dp else 260.dp)))
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) { info();actions() }
            }
        } else Column(verticalArrangement=Arrangement.spacedBy(if(phone) 16.dp else 8.dp)) {
            if(hasCover && !stacked) Row(horizontalArrangement=Arrangement.spacedBy(if(phone) 16.dp else 12.dp)) {
                cover(Modifier.width(available*.32f));Column(Modifier.weight(1f)){info()}
            } else {
                if(hasCover)cover(Modifier.width(available * if(aspect>1)1f else .65f).align(Alignment.CenterHorizontally))
                info()
            }
            Column(verticalArrangement=Arrangement.spacedBy(if(phone) 12.dp else 8.dp)) { actions() }
        }
    }
}
