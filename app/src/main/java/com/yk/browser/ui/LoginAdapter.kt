package com.yk.browser.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import com.yk.browser.R
import com.yk.browser.crypto.CryptoManager
import com.yk.browser.data.SavedLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginAdapter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onDelete: suspend (SavedLogin) -> Unit,
    private val onCountChanged: ((Int) -> Unit)? = null
) : RecyclerView.Adapter<LoginAdapter.Holder>() {

    private val items = mutableListOf<SavedLogin>()
    private var allItems: List<SavedLogin> = emptyList()
    private var query: String = ""
    private val revealHandler = Handler(Looper.getMainLooper())

    fun submit(list: List<SavedLogin>) {
        allItems = list
        rebuild()
        onCountChanged?.invoke(items.size)
    }

    fun filter(q: String) {
        query = q.trim()
        rebuild()
    }

    private fun rebuild() {
        val filtered = if (query.isEmpty()) allItems
        else allItems.filter {
            it.host.contains(query, ignoreCase = true) ||
                it.username.contains(query, ignoreCase = true)
        }
        items.clear()
        items.addAll(filtered)
        notifyDataSetChanged()
    }

    /** Masks a username/email: first part visible, middle hidden, domain visible. */
    fun maskUsername(username: String): String {
        if (username.isEmpty()) return "(no username)"
        val at = username.indexOf('@')
        return if (at > 0) {
            val head = username.substring(0, at)
            val shown = head.take(4)
            "$shown••••${username.substring(at)}"
        } else {
            username.take(3) + "••••"
        }
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val tvLetter: TextView = view.findViewById(R.id.tvLetter)
        val ivFavicon: ImageView = view.findViewById(R.id.ivFavicon)
        val tvHost: TextView = view.findViewById(R.id.tvHost)
        val tvUser: TextView = view.findViewById(R.id.tvUser)
        val tvPassword: TextView = view.findViewById(R.id.tvPassword)
        val btnEye: ImageButton = view.findViewById(R.id.btnEye)
        val btnMore: ImageButton = view.findViewById(R.id.btnMore)
        var revealRunnable: Runnable? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_login, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val login = items[position]
        holder.tvLetter.text = login.host.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        FaviconLoader.applyPlaceholder(holder.itemView.context, holder.tvLetter, login.host)
        FaviconLoader.load(login.host, holder.ivFavicon, holder.tvLetter, scope)
        holder.tvHost.text = login.host
        holder.tvUser.text = maskUsername(login.username)
        holder.tvPassword.visibility = View.GONE
        holder.btnEye.setImageResource(R.drawable.ic_eye)
        holder.revealRunnable?.let { revealHandler.removeCallbacks(it) }
        holder.revealRunnable = null

        // Eye: reveal the password for 5 seconds, then hide it again.
        holder.btnEye.setOnClickListener {
            if (holder.tvPassword.visibility == View.VISIBLE) {
                hidePassword(holder)
                return@setOnClickListener
            }
            scope.launch(Dispatchers.IO) {
                val password = try { CryptoManager.decrypt(login.passwordEncrypted) } catch (e: Exception) { "" }
                withContext(Dispatchers.Main) {
                    if (holder.adapterPosition == RecyclerView.NO_POSITION) return@withContext
                    holder.tvPassword.text = password
                    holder.tvPassword.visibility = View.VISIBLE
                    holder.btnEye.setImageResource(R.drawable.ic_eye_off)
                    val runnable = Runnable { hidePassword(holder) }
                    holder.revealRunnable = runnable
                    revealHandler.postDelayed(runnable, 5_000)
                }
            }
        }

        val showMenu = {
            PopupMenu(holder.itemView.context, holder.btnMore).apply {
                menu.add("পাসওয়ার্ড কপি করুন")
                menu.add("মুছুন")
                setOnMenuItemClickListener { item ->
                    when (item.title) {
                        "পাসওয়ার্ড কপি করুন" -> copyPassword(login)
                        "মুছুন" -> deleteLogin(holder, login)
                    }
                    true
                }
            }.show()
        }
        holder.btnMore.setOnClickListener { showMenu() }
        holder.itemView.setOnLongClickListener { showMenu(); true }
    }

    private fun hidePassword(holder: Holder) {
        holder.revealRunnable?.let { revealHandler.removeCallbacks(it) }
        holder.revealRunnable = null
        holder.tvPassword.visibility = View.GONE
        holder.btnEye.setImageResource(R.drawable.ic_eye)
    }

    private fun copyPassword(login: SavedLogin) {
        scope.launch(Dispatchers.IO) {
            val password = try { CryptoManager.decrypt(login.passwordEncrypted) } catch (e: Exception) { "" }
            withContext(Dispatchers.Main) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("password", password))
                Toast.makeText(context, "Password copied", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun deleteLogin(holder: Holder, login: SavedLogin) {
        scope.launch(Dispatchers.IO) {
            onDelete(login)
            withContext(Dispatchers.Main) {
                allItems = allItems.filter { it != login }
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    items.removeAt(pos)
                    notifyItemRemoved(pos)
                    onCountChanged?.invoke(items.size)
                }
            }
        }
    }
}
