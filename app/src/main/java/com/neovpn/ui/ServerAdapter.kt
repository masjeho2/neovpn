package com.neovpn.ui

import android.content.Intent
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.neovpn.R
import com.neovpn.dto.ProfileItem
import com.neovpn.dto.QuotaState
import com.neovpn.dto.SubscriptionItem
import com.neovpn.handler.MmkvManager
import com.neovpn.network.QuotaClient
import com.neovpn.util.QuotaFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Daftar server berkelompok (per subscription).
 * - Grup dikenali lewat GUID (bukan nama), jadi dua subscription bernama sama tidak bentrok.
 * - Baris yang tersembunyi benar-benar dikeluarkan dari daftar (tidak lagi memakai view 0x0).
 * - Data subscription/server terpilih di-cache saat updateData, bukan dibaca dari disk tiap bind.
 */
class ServerAdapter(
    private val onServerClick: (ProfileItem) -> Unit,
    private val onMoreClick: (ProfileItem) -> Unit,
    private val onRefreshGroup: (String) -> Unit,
    private val scope: LifecycleOwner,
    private val appContext: android.content.Context,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val TYPE_HEADER = 0
        const val TYPE_SERVER = 1
        private const val MANUAL_KEY = "manual"
        private const val QUOTA_STALE_MS = 60_000L
    }

    private class Group(
        val key: String,
        val title: String,
        val sub: SubscriptionItem?,
        val servers: List<ProfileItem>,
    )

    private sealed class Row {
        class Header(val group: Group) : Row()
        class Server(val profile: ProfileItem) : Row()
    }

    private val groups = ArrayList<Group>()
    private val rows = ArrayList<Row>()
    private val expanded = HashSet<String>()
    private val seenGroups = HashSet<String>()
    private var selectedGuid: String? = null

    private val quotaResults = HashMap<String, QuotaClient.Result>()
    private val quotaFetchedAt = HashMap<String, Long>()
    private val quotaJobs = HashMap<String, Job>()
    private var quotaPeriodicJob: Job? = null

    class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvHeader: TextView = view.findViewById(R.id.tv_section_header)
        val tvTimestamp: TextView = view.findViewById(R.id.tv_sub_timestamp)
        val tvQuota: TextView = view.findViewById(R.id.tv_quota)
        val btnRefresh: ImageButton = view.findViewById(R.id.btn_refresh_sub)
        val btnExpand: ImageButton = view.findViewById(R.id.btn_expand)
    }

    class ServerViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvProtocol: TextView = view.findViewById(R.id.tv_protocol)
        val tvServerName: TextView = view.findViewById(R.id.tv_server_name)
        val tvServerAddress: TextView = view.findViewById(R.id.tv_server_address)
        val tvLatency: TextView = view.findViewById(R.id.tv_latency)
        val btnMore: ImageButton = view.findViewById(R.id.btn_more)
        val tvActiveBadge: TextView = view.findViewById(R.id.tv_active_badge)
        val viewActiveBar: View = view.findViewById(R.id.view_active_bar)
    }

    override fun getItemViewType(position: Int): Int =
        if (rows[position] is Row.Header) TYPE_HEADER else TYPE_SERVER

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderViewHolder(inflater.inflate(R.layout.item_section_header, parent, false))
        } else {
            ServerViewHolder(inflater.inflate(R.layout.item_server, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> bindHeader(holder as HeaderViewHolder, row.group)
            is Row.Server -> bindServer(holder as ServerViewHolder, row.profile)
        }
    }

    // ------------------------------------------------------------------ header

    private fun bindHeader(holder: HeaderViewHolder, group: Group) {
        val ctx = holder.itemView.context
        holder.tvHeader.text = group.title
        val sub = group.sub

        if (sub != null) {
            holder.btnRefresh.visibility = View.VISIBLE
            holder.tvTimestamp.visibility = View.VISIBLE
            holder.tvTimestamp.text = if (sub.lastUpdate > 0) {
                val sdf = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
                ctx.getString(R.string.updated_at, sdf.format(Date(sub.lastUpdate)))
            } else {
                ctx.getString(R.string.updated_never)
            }
            holder.btnRefresh.setOnClickListener { onRefreshGroup(sub.guid) }
            holder.tvHeader.setOnClickListener {
                val intent = Intent(ctx, EditSubscriptionActivity::class.java)
                intent.putExtra("sub_guid", sub.guid)
                ctx.startActivity(intent)
            }
            bindQuota(holder, group.key, sub.url)
        } else {
            holder.btnRefresh.visibility = View.GONE
            holder.tvTimestamp.visibility = View.GONE
            holder.tvQuota.visibility = View.GONE
            holder.tvHeader.setOnClickListener(null)
        }

        val isExpanded = expanded.contains(group.key)
        holder.btnExpand.rotation = if (isExpanded) 0f else 270f
        val toggle = View.OnClickListener {
            if (!expanded.remove(group.key)) expanded.add(group.key)
            rebuildRows()
            notifyDataSetChanged()
        }
        holder.btnExpand.setOnClickListener(toggle)
    }

    private fun bindQuota(holder: HeaderViewHolder, key: String, url: String) {
        if (url.isBlank()) {
            holder.tvQuota.visibility = View.GONE
            return
        }
        val ctx = holder.itemView.context
        val cached = quotaResults[key]
        if (cached == null) {
            holder.tvQuota.text = QuotaFormat.displayText(ctx, QuotaState.LOADING, null)
            holder.tvQuota.setTextColor(ctx.getColor(QuotaFormat.colorRes(QuotaState.LOADING, null)))
            holder.tvQuota.visibility = View.VISIBLE
        } else if (cached.state == QuotaState.UNSUPPORTED) {
            holder.tvQuota.visibility = View.GONE
        } else {
            holder.tvQuota.text = QuotaFormat.displayText(ctx, cached.state, cached.data)
            holder.tvQuota.setTextColor(ctx.getColor(QuotaFormat.colorRes(cached.state, cached.data)))
            holder.tvQuota.visibility = View.VISIBLE
        }

        val age = System.currentTimeMillis() - (quotaFetchedAt[key] ?: 0L)
        if (cached == null || age > QUOTA_STALE_MS) fetchQuota(key, url, force = false)
    }

    private fun fetchQuota(key: String, url: String, force: Boolean) {
        if (quotaJobs[key]?.isActive == true && !force) return
        quotaJobs[key]?.cancel()
        quotaJobs[key] = scope.lifecycleScope.launch {
            val result = QuotaClient.fetchQuota(appContext, url, forceRefresh = force)
            quotaResults[key] = result
            quotaFetchedAt[key] = System.currentTimeMillis()
            val idx = rows.indexOfFirst { it is Row.Header && it.group.key == key }
            if (idx >= 0) notifyItemChanged(idx)
        }
    }

    // ------------------------------------------------------------------ server

    private fun bindServer(holder: ServerViewHolder, server: ProfileItem) {
        val ctx = holder.itemView.context

        val network = if (server.network.isNotEmpty() && server.network != "tcp") " / ${server.network.uppercase()}" else ""
        holder.tvProtocol.text = "${server.configType.desc}$network"
        val bg = holder.tvProtocol.background
        if (bg != null) bg.mutate().setTint(getProtocolColor(server.configType.name))
        else holder.tvProtocol.setBackgroundColor(getProtocolColor(server.configType.name))

        holder.tvServerName.text = server.remarks
        holder.tvServerAddress.text = "${server.address}:${server.port}"

        if (server.lastLatency > 0) {
            holder.tvLatency.text = "${server.lastLatency} ms"
            holder.tvLatency.setTextColor(
                ctx.getColor(
                    when {
                        server.lastLatency < 200 -> R.color.status_connected
                        server.lastLatency < 500 -> R.color.status_connecting
                        else -> R.color.status_disconnected
                    }
                )
            )
        } else {
            holder.tvLatency.text = "--"
            holder.tvLatency.setTextColor(ctx.getColor(R.color.text_secondary))
        }

        val isActive = server.guid == selectedGuid
        holder.tvActiveBadge.visibility = if (isActive) View.VISIBLE else View.GONE
        holder.viewActiveBar.visibility = if (isActive) View.VISIBLE else View.GONE
        holder.itemView.isSelected = isActive
        holder.tvServerName.setTextColor(ctx.getColor(if (isActive) R.color.accent else R.color.text_primary))

        holder.itemView.setOnClickListener { onServerClick(server) }
        holder.btnMore.setOnClickListener { onMoreClick(server) }
    }

    // -------------------------------------------------------------------- data

    fun updateData(servers: List<ProfileItem>) {
        selectedGuid = MmkvManager.getSelectedServer()?.guid

        val grouped = servers.groupBy { it.subid.ifEmpty { MANUAL_KEY } }
        groups.clear()
        // Semua subscription ditampilkan, meski kosong.
        for ((guid, sub) in MmkvManager.getSubscriptionList()) {
            groups.add(Group(guid, sub.remarks, sub, grouped[guid] ?: emptyList()))
        }
        val manual = grouped[MANUAL_KEY] ?: emptyList()
        if (manual.isNotEmpty()) groups.add(Group(MANUAL_KEY, "Manual Servers", null, manual))

        // Grup baru terbuka secara default; pilihan user pada grup lama dipertahankan.
        for (g in groups) if (seenGroups.add(g.key)) expanded.add(g.key)

        val liveKeys = groups.map { it.key }.toSet()
        quotaResults.keys.retainAll(liveKeys)
        quotaFetchedAt.keys.retainAll(liveKeys)

        rebuildRows()
        notifyDataSetChanged()
    }

    private fun rebuildRows() {
        rows.clear()
        for (g in groups) {
            rows.add(Row.Header(g))
            if (expanded.contains(g.key)) g.servers.forEach { rows.add(Row.Server(it)) }
        }
    }

    // ------------------------------------------------------------------- quota

    /** Segarkan kuota tiap 60 detik selama VPN tersambung (hanya header yang berubah). */
    fun startPeriodicQuotaRefresh() {
        if (quotaPeriodicJob?.isActive == true) return
        quotaPeriodicJob = scope.lifecycleScope.launch {
            while (isActive) {
                delay(60_000L)
                groups.forEach { g ->
                    val url = g.sub?.url
                    if (!url.isNullOrBlank()) fetchQuota(g.key, url, force = false)
                }
            }
        }
    }

    fun stopPeriodicQuotaRefresh() {
        quotaPeriodicJob?.cancel()
        quotaPeriodicJob = null
    }

    /** Dipanggil tombol refresh di header: abaikan cache. */
    fun forceRefreshQuota(subGuid: String) {
        val url = groups.firstOrNull { it.key == subGuid }?.sub?.url ?: return
        fetchQuota(subGuid, url, force = true)
    }

    private fun getProtocolColor(protocol: String): Int = when (protocol) {
        "VMESS" -> Color.parseColor("#7C4DFF")
        "VLESS" -> Color.parseColor("#00BCD4")
        "TROJAN" -> Color.parseColor("#FF6E40")
        "SHADOWSOCKS" -> Color.parseColor("#2EAD73")
        "HYSTERIA2" -> Color.parseColor("#FF5252")
        else -> Color.parseColor("#6C63FF")
    }
}
