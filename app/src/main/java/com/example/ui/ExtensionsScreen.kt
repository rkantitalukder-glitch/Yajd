package com.example.ui

import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.model.InstalledExtension
import com.example.ui.theme.DeepSpaceBg
import com.example.ui.theme.DeepSpaceCard
import com.example.ui.theme.DeepSpaceCardBorder
import com.example.ui.theme.DeepSpaceSurface
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.NeonGreen
import com.example.ui.theme.NeonPurple
import com.example.ui.theme.NeonRed
import com.example.ui.theme.SolarOrange
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun ExtensionsScreen(
  extensions: List<InstalledExtension>,
  selectedPopupExtension: InstalledExtension?,
  onInstallExtensionUri: (android.net.Uri) -> Unit,
  onToggleExtension: (String) -> Unit,
  onRemoveExtension: (String) -> Unit,
  onOpenPopup: (InstalledExtension) -> Unit,
  onClosePopup: () -> Unit,
  createPopupWebView: (InstalledExtension) -> WebView,
  onBackToBrowser: () -> Unit,
  modifier: Modifier = Modifier,
) {
  BackHandler(enabled = selectedPopupExtension == null) {
    onBackToBrowser()
  }

  val filePickerLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
      if (uri != null) {
        onInstallExtensionUri(uri)
      }
    }

  Column(
    modifier =
      modifier
        .fillMaxSize()
        .background(DeepSpaceBg)
        .padding(horizontal = 12.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // Lamur-style Header + Add Extension (.zip / .crx) Button
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(14.dp))
          .background(DeepSpaceCard)
          .border(1.dp, DeepSpaceCardBorder, RoundedCornerShape(14.dp))
          .padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Default.Extension,
          contentDescription = null,
          tint = NeonPurple,
          modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Lamur-Style Extension Manager",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary,
          )
          Text(
            text = "Install Captcha Solver or helper extensions (.zip / .crx). Enabled extensions auto-inject into all 4 tabs and iframes.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
          )
        }
      }

      Button(
        onClick = {
          filePickerLauncher.launch(
            arrayOf(
              "application/zip",
              "application/x-zip-compressed",
              "application/x-chrome-extension",
              "application/octet-stream",
              "*/*",
            )
          )
        },
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
        contentPadding = PaddingValues(0.dp),
        shape = RoundedCornerShape(12.dp),
        modifier =
          Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(
              Brush.horizontalGradient(listOf(NeonPurple, ElectricBlue, SolarOrange)),
              RoundedCornerShape(12.dp),
            )
            .testTag("add_extension_button"),
      ) {
        Icon(
          imageVector = Icons.Default.AddCircleOutline,
          contentDescription = null,
          tint = TextPrimary,
          modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = stringResource(R.string.add_extension_btn),
          style = MaterialTheme.typography.titleSmall,
          color = TextPrimary,
          fontWeight = FontWeight.Bold,
        )
      }
    }

    if (extensions.isEmpty()) {
      Box(
        modifier =
          Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(14.dp))
            .background(DeepSpaceCard)
            .border(1.dp, DeepSpaceCardBorder, RoundedCornerShape(14.dp))
            .padding(24.dp),
        contentAlignment = Alignment.Center,
      ) {
        Column(
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Default.Extension,
            contentDescription = null,
            tint = TextMuted,
            modifier = Modifier.size(36.dp),
          )
          Text(
            text = "No User Extensions Installed",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary,
          )
          Text(
            text = "Tap \"Add Extension (.zip / .crx)\" above to load a Captcha Solver extension (e.g., NopeCHA, Buster, 2Captcha).",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
          )
        }
      }
    } else {
      LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("extensions_list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        items(extensions, key = { it.id }) { ext ->
          ExtensionItemCard(
            ext = ext,
            onToggle = { onToggleExtension(ext.id) },
            onOpenPopup = { onOpenPopup(ext) },
            onRemove = { onRemoveExtension(ext.id) },
          )
        }
      }
    }
  }

  if (selectedPopupExtension != null) {
    ExtensionPopupDialog(
      ext = selectedPopupExtension,
      createPopupWebView = createPopupWebView,
      onDismiss = onClosePopup,
    )
  }
}

@Composable
private fun ExtensionItemCard(
  ext: InstalledExtension,
  onToggle: () -> Unit,
  onOpenPopup: () -> Unit,
  onRemove: () -> Unit,
) {
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(DeepSpaceCard)
        .border(
          1.dp,
          if (ext.enabled) NeonPurple.copy(alpha = 0.65f) else DeepSpaceCardBorder,
          RoundedCornerShape(12.dp),
        )
        .padding(12.dp)
        .testTag("extension_card_${ext.id}"),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "${ext.name} v${ext.version}",
          style = MaterialTheme.typography.titleSmall,
          color = TextPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (ext.description.isNotBlank()) {
          Text(
            text = ext.description,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Text(
          text = "${ext.contentScripts.size} script rule(s) • ${ext.backgroundScripts.size} background worker(s)",
          style = MaterialTheme.typography.labelSmall,
          color = if (ext.enabled) NeonGreen else TextMuted,
        )
      }

      Switch(
        checked = ext.enabled,
        onCheckedChange = { onToggle() },
        colors =
          SwitchDefaults.colors(
            checkedThumbColor = TextPrimary,
            checkedTrackColor = NeonPurple,
            uncheckedThumbColor = TextSecondary,
            uncheckedTrackColor = DeepSpaceBg,
          ),
        modifier = Modifier.testTag("extension_toggle_${ext.id}"),
      )
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (!ext.popupPath.isNullOrBlank()) {
        OutlinedButton(
          onClick = onOpenPopup,
          shape = RoundedCornerShape(8.dp),
          modifier = Modifier.weight(1f).height(48.dp).testTag("extension_popup_${ext.id}"),
        ) {
          Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("Open Popup", style = MaterialTheme.typography.labelMedium)
        }
      }
      OutlinedButton(
        onClick = onRemove,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.height(48.dp).testTag("extension_delete_${ext.id}"),
      ) {
        Icon(
          Icons.Default.DeleteOutline,
          contentDescription = stringResource(R.string.cd_delete_extension),
          tint = NeonRed,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text("Remove", color = NeonRed, style = MaterialTheme.typography.labelMedium)
      }
    }
  }
}

@Composable
private fun ExtensionPopupDialog(
  ext: InstalledExtension,
  createPopupWebView: (InstalledExtension) -> WebView,
  onDismiss: () -> Unit,
) {
  val popupWebView = remember(ext.id) { createPopupWebView(ext) }

  DisposableEffect(ext.id) {
    onDispose {
      (popupWebView.parent as? ViewGroup)?.removeView(popupWebView)
      runCatching {
        popupWebView.stopLoading()
        popupWebView.destroy()
      }
    }
  }

  Dialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth(0.92f)
          .height(500.dp)
          .clip(RoundedCornerShape(16.dp))
          .background(DeepSpaceSurface)
          .border(1.dp, NeonPurple, RoundedCornerShape(16.dp))
    ) {
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .background(DeepSpaceCard)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = ext.name,
          style = MaterialTheme.typography.titleMedium,
          color = TextPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
          Icon(Icons.Default.Close, contentDescription = "Close extension popup", tint = TextPrimary)
        }
      }
      AndroidView(
        factory = {
          popupWebView.also { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
          }
        },
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
}
