package io.github.darkboyjyoti.morpheupdater.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.darkboyjyoti.morpheupdater.BuildConfig
import io.github.darkboyjyoti.morpheupdater.R
import io.github.darkboyjyoti.morpheupdater.data.DownloadFiles
import io.github.darkboyjyoti.morpheupdater.data.DownloadPhase
import io.github.darkboyjyoti.morpheupdater.data.DownloadStore
import io.github.darkboyjyoti.morpheupdater.data.InstalledApps
import io.github.darkboyjyoti.morpheupdater.data.Prefs
import io.github.darkboyjyoti.morpheupdater.data.Release
import io.github.darkboyjyoti.morpheupdater.data.ReleaseAsset
import io.github.darkboyjyoti.morpheupdater.data.SelfUpdate
import io.github.darkboyjyoti.morpheupdater.data.SupportResult
import io.github.darkboyjyoti.morpheupdater.data.UpdateRepository
import io.github.darkboyjyoti.morpheupdater.data.UpdateRow
import io.github.darkboyjyoti.morpheupdater.databinding.ActivityMainBinding
import io.github.darkboyjyoti.morpheupdater.install.InstallResultReceiver
import io.github.darkboyjyoti.morpheupdater.install.InstallTracker
import io.github.darkboyjyoti.morpheupdater.install.Installer
import io.github.darkboyjyoti.morpheupdater.service.DownloadService
import io.github.darkboyjyoti.morpheupdater.service.NetworkPolicy
import io.github.darkboyjyoti.morpheupdater.service.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_INSTALL_PACKAGE = "auto_install_package"
        private const val EXTRA_INSTALL_PATH = "auto_install_path"
        private const val EXTRA_INSTALL_TAG = "auto_install_tag"

        fun intentForInstall(
            context: Context,
            packageName: String,
            filePath: String,
            tag: String?,
        ): Intent = Intent(context, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            putExtra(EXTRA_INSTALL_PACKAGE, packageName)
            putExtra(EXTRA_INSTALL_PATH, filePath)
            putExtra(EXTRA_INSTALL_TAG, tag)
        }
    }

    private lateinit var binding: ActivityMainBinding
    private val adapter = UpdateAdapter(::onRowAction)

    private var rows: List<UpdateRow> = emptyList()
    private var currentRelease: Release? = null
    private var selfUpdate: SelfUpdate? = null
    private var loading = false
    private var lastLoadAt = 0L
    private var loadedRepo: String? = null
    private var requestedRepo: String? = null
    private var splashHidden = false
    private var installing: Set<String> = emptySet()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            rebuildRows()
            refreshDownloadedFiles()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UiUtils.applyEdgeToEdge(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiUtils.applySystemBarInsets(binding.root, binding.toolbar)

        val header = layoutInflater.inflate(R.layout.view_header, binding.toolbar, false)
        binding.toolbar.addView(
            header,
            Toolbar.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ),
        )

        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_installer -> {
                    startActivity(Intent(this, InstallerActivity::class.java))
                    true
                }
                R.id.action_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }

        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter
        binding.swipeRefresh.setOnRefreshListener { load(force = true) }
        binding.selfUpdateButton.setOnClickListener { onSelfUpdateClick() }

        DownloadStore.states.observe(this) { states ->
            adapter.setStates(states)
            renderSelfUpdate()
            if (states.values.any { it.phase == DownloadPhase.DOWNLOADED }) {
                refreshDownloadedFiles()
            }
        }

        InstallTracker.packages.observe(this) { packages ->
            installing = packages
            adapter.setInstalling(packages)
            renderSelfUpdate()
        }

        binding.splashLogo.alpha = 0f
        binding.splashLogo.scaleX = 0.82f
        binding.splashLogo.scaleY = 0.82f
        binding.splashLogo.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .start()

        ContextCompat.registerReceiver(
            this,
            installReceiver,
            IntentFilter(InstallResultReceiver.ACTION_RESULT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        maybeRequestNotificationPermission()
        loadCachedThenRefresh()
        handleInstallExtras(intent)
    }

    override fun onResume() {
        super.onResume()
        val currentRepo = Prefs(this).repo
        val repoChanged = (loadedRepo != null && loadedRepo != currentRepo) ||
            (requestedRepo != null && requestedRepo != currentRepo)
        if (repoChanged) {
            rows = emptyList()
            currentRelease = null
            loadedRepo = null
            load(force = true)
        } else if (lastLoadAt > 0L && System.currentTimeMillis() - lastLoadAt > 60_000L) {
            load(force = false)
        }
        refreshDownloadedFiles()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallExtras(intent)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(installReceiver) }
        super.onDestroy()
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            Prefs(this).notifications &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun loadCachedThenRefresh() {
        lifecycleScope.launch {
            val cached = withContext(Dispatchers.IO) {
                UpdateRepository.loadCachedRelease(this@MainActivity)
            }
            if (cached != null) {
                val builtRows = withContext(Dispatchers.IO) {
                    UpdateRepository.buildRows(this@MainActivity, cached)
                }
                currentRelease = cached
                rows = builtRows
                loadedRepo = Prefs(this@MainActivity).repo
                render(cached)
            }
            hideSplash()
            load(force = false)
        }
    }

    private fun checkForSelfUpdate() {
        lifecycleScope.launch {
            val found = runCatching {
                UpdateRepository.checkSelfUpdate(this@MainActivity, BuildConfig.VERSION_CODE)
            }.getOrNull()
            selfUpdate = found
            renderSelfUpdate()
        }
    }

    private fun renderSelfUpdate() {
        val update = selfUpdate
        if (update == null || update.versionCode <= BuildConfig.VERSION_CODE.toLong()) {
            binding.selfUpdateCard.isVisible = false
            return
        }
        binding.selfUpdateCard.isVisible = true
        binding.selfUpdateDetail.text = getString(R.string.self_update_detail, update.versionName)

        val selfPkg = BuildConfig.APPLICATION_ID
        val state = DownloadStore.states.value?.get(selfPkg)
        val isInstalling = selfPkg in installing
        val downloaded = DownloadFiles.findFor(this, selfPkg, update.versionCode, "updater-latest")

        when {
            isInstalling -> {
                binding.selfUpdateButton.setText(R.string.action_installing)
                binding.selfUpdateButton.isEnabled = false
            }
            state?.phase == DownloadPhase.QUEUED -> {
                binding.selfUpdateButton.setText(R.string.action_queued)
                binding.selfUpdateButton.isEnabled = false
            }
            state?.phase == DownloadPhase.DOWNLOADING -> {
                binding.selfUpdateButton.text = getString(R.string.action_downloading, state.progress)
                binding.selfUpdateButton.isEnabled = false
            }
            downloaded != null -> {
                binding.selfUpdateButton.setText(R.string.action_install_now)
                binding.selfUpdateButton.isEnabled = true
            }
            else -> {
                binding.selfUpdateButton.setText(R.string.action_update)
                binding.selfUpdateButton.isEnabled = true
            }
        }
    }

    private fun onSelfUpdateClick() {
        val update = selfUpdate ?: return
        val selfPkg = BuildConfig.APPLICATION_ID
        val downloaded = DownloadFiles.findFor(this, selfPkg, update.versionCode, "updater-latest")
        if (downloaded != null) {
            requestInstall(downloaded, selfPkg, "updater-latest")
            return
        }

        val prefs = Prefs(this)
        if (!NetworkPolicy.canDownload(this, prefs)) {
            toast(getString(R.string.waiting_for_wifi))
            return
        }

        val row = UpdateRow(
            appName = getString(R.string.app_name),
            packageName = selfPkg,
            asset = ReleaseAsset(
                fileName = "morphe-builds-updater.apk",
                url = update.apkUrl,
                packageName = selfPkg,
                label = getString(R.string.app_name),
                versionName = update.versionName,
                versionCode = update.versionCode,
                minSdk = null,
                targetSdk = null,
                abis = emptyList(),
                size = update.size,
                sha256 = update.sha256,
                signerSha256 = null,
                iconUrl = null,
                releaseTag = "updater-latest",
            ),
            installedVersionName = BuildConfig.VERSION_NAME,
            installedVersionCode = BuildConfig.VERSION_CODE.toLong(),
            installedSignerSha256 = null,
            support = SupportResult.Supported,
            upToDate = false,
            signatureConflict = false,
            downloadedFile = null,
            releaseTag = "updater-latest",
        )
        try {
            DownloadService.start(this, row)
            toast(getString(R.string.toast_started))
        } catch (_: Exception) {
            toast(getString(R.string.toast_queued))
        }
    }

    private fun load(force: Boolean) {
        if (loading) return
        val repoAtStart = Prefs(this).repo
        requestedRepo = repoAtStart
        loading = true
        if (force || rows.isEmpty()) binding.swipeRefresh.isRefreshing = true

        lifecycleScope.launch {
            try {
                val release = withContext(Dispatchers.IO) {
                    UpdateRepository.loadRelease(this@MainActivity, force)
                }
                val builtRows = withContext(Dispatchers.IO) {
                    UpdateRepository.buildRows(this@MainActivity, release)
                }
                currentRelease = release
                rows = builtRows
                loadedRepo = repoAtStart
                lastLoadAt = System.currentTimeMillis()
                Prefs(this@MainActivity).lastCheckMillis = lastLoadAt
                render(release)
                checkForSelfUpdate()
            } catch (error: Exception) {
                binding.statusTitle.setText(R.string.status_offline)
                if (rows.isEmpty()) {
                    binding.emptyText.text = UiUtils.friendlyError(this@MainActivity, error)
                } else {
                    toast(UiUtils.friendlyError(this@MainActivity, error))
                }
            } finally {
                loading = false
                binding.swipeRefresh.isRefreshing = false
                hideSplash()
                updateEmptyState()
                if (repoAtStart != Prefs(this@MainActivity).repo) {
                    rows = emptyList()
                    currentRelease = null
                    loadedRepo = null
                    load(force = true)
                }
            }
        }
    }

    private fun render(release: Release) {
        val prefs = Prefs(this)
        binding.repoLabel.text = prefs.repo

        val lastChecked = prefs.lastCheckMillis
        binding.statusDetail.text = if (lastChecked > 0L) {
            getString(R.string.status_last_checked, UiUtils.formatDate(lastChecked))
        } else {
            getString(R.string.status_never)
        }

        val pending = rows.count { !it.upToDate && it.canInstall }
        if (pending == 0) {
            Notifications.cancelSummary(this)
            prefs.lastNotifiedKey = null
        }
        binding.statusTitle.text = if (pending > 0) {
            resources.getQuantityString(R.plurals.status_updates_available, pending, pending)
        } else {
            getString(R.string.status_ready)
        }

        adapter.submit(rows, DownloadStore.states.value.orEmpty(), installing)
        updateEmptyState()
    }

    private fun updateEmptyState() {
        val empty = rows.isEmpty() && !loading
        binding.emptyState.isVisible = empty
        if (empty) {
            binding.emptyText.setText(R.string.empty_no_builds)
        }
    }

    private fun rebuildRows() {
        val release = currentRelease ?: return
        lifecycleScope.launch {
            val builtRows = withContext(Dispatchers.IO) {
                UpdateRepository.buildRows(this@MainActivity, release)
            }
            rows = builtRows
            render(release)
        }
    }

    private fun refreshDownloadedFiles() {
        if (rows.isEmpty()) return
        val updated = rows.map { row ->
            if (row.downloadedFile?.isFile == true) {
                row
            } else {
                row.copy(
                    downloadedFile = DownloadFiles.findFor(
                        this,
                        row.packageName,
                        row.asset.versionCode,
                        row.releaseTag,
                    ),
                )
            }
        }
        if (updated != rows) {
            rows = updated
            adapter.submit(rows, DownloadStore.states.value.orEmpty(), installing)
        }
    }

    private fun onRowAction(row: UpdateRow) {
        if (!row.canInstall) {
            toast(UiUtils.supportMessage(this, row.support) ?: getString(R.string.support_unsupported))
            return
        }

        if (row.upToDate) return

        val file = row.downloadedFile?.takeIf { it.isFile }
            ?: DownloadFiles.findFor(this, row.packageName, row.asset.versionCode, row.releaseTag)

        if (file != null) {
            requestInstall(file, row.packageName, row.releaseTag)
            return
        }

        val prefs = Prefs(this)
        if (!NetworkPolicy.canDownload(this, prefs)) {
            toast(getString(R.string.waiting_for_wifi))
            return
        }

        try {
            DownloadService.start(this, row)
            toast(getString(R.string.toast_started))
        } catch (_: Exception) {
            toast(getString(R.string.toast_queued))
        }
    }

    private fun requestInstall(file: File, packageName: String, tag: String?) {
        if (packageName in installing) return
        InstallTracker.begin(packageName)
        lifecycleScope.launch {
            when (val result = Installer.start(this@MainActivity, file, packageName, tag)) {
                Installer.StartResult.Started -> toast(getString(R.string.toast_installed))
                Installer.StartResult.NeedPermission -> {
                    InstallTracker.finish(packageName)
                    UiUtils.showInstallPermissionDialog(this@MainActivity)
                }
                is Installer.StartResult.Failed -> {
                    InstallTracker.finish(packageName)
                    toast(getString(R.string.error_install_failed, result.message))
                }
            }
        }
    }

    private fun hideSplash() {
        if (splashHidden) return
        splashHidden = true
        binding.splash.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { binding.splash.isVisible = false }
            .start()
    }

    private fun handleInstallExtras(intent: Intent?) {
        if (intent == null) return
        val path = intent.getStringExtra(EXTRA_INSTALL_PATH) ?: return
        val packageName = intent.getStringExtra(EXTRA_INSTALL_PACKAGE) ?: return
        val tag = intent.getStringExtra(EXTRA_INSTALL_TAG)
        intent.removeExtra(EXTRA_INSTALL_PATH)
        intent.removeExtra(EXTRA_INSTALL_PACKAGE)
        intent.removeExtra(EXTRA_INSTALL_TAG)

        Notifications.cancelReady(this, packageName)
        val file = File(path)
        if (!file.isFile) {
            val installed = InstalledApps.get(this, packageName)
            val trackedTag = Prefs(this).installedTag(packageName)
            val alreadyUpdated = installed != null &&
                (tag == null || trackedTag == tag)
            if (!alreadyUpdated) {
                toast(getString(R.string.error_file_missing))
            }
            return
        }
        binding.root.post { requestInstall(file, packageName, tag) }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
