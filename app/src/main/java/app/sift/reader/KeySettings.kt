package app.sift.reader

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.*

class KeySettings(private val host: Activity, private val keys: ApiKeys, private val refresh: () -> Unit) {
    private fun toast(text: String) = Toast.makeText(host,text,Toast.LENGTH_LONG).show()
    fun show(service: Service) {
        val pool = try { keys.pool(service) } catch (e: ReaderError) { toast(e.explanation); return }
        val names = pool.names
        val rows = mutableListOf<Pair<String,()->Unit>>()
        fun update(block: KeyPool.()->Unit) {
            try {
                keys.update(service,block)
                refresh()
                show(service)
            } catch (e: Exception) { toast("无法保存，请检查密钥和名称") }
        }
        fun choices(title:String, options:List<String>, current:Int, choose:(Int)->Unit) {
            AlertDialog.Builder(host).setTitle(title).setSingleChoiceItems(options.toTypedArray(),current) { dialog,i ->
                dialog.dismiss()
                choose(i)
            }.setNegativeButton("取消",null).show()
        }
        rows.add("＋ 添加密钥" to {
            val form = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL; setPadding(48,12,48,0) }
            val label = EditText(host).apply { hint = "名称，例如「个人」"; isSingleLine = true }
            val secret = EditText(host).apply {
                hint = "API Key"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            form.addView(label)
            form.addView(secret)
            val dialog = AlertDialog.Builder(host).setTitle(service.title).setView(form)
                .setPositiveButton("添加",null).setNegativeButton("取消",null).show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    keys.update(service) { add(label.text.toString().trim(),secret.text.toString().trim()) }
                    dialog.dismiss()
                    refresh()
                    show(service)
                } catch (e: IllegalArgumentException) { toast(e.message ?: "输入无效") }
                catch (_: Exception) { toast("密钥加密保存失败") }
            }
        })
        if (names.isNotEmpty()) {
            val strategy = if (pool.rotation) "轮询" else "固定 · " + pool.primary
            rows.add("默认路由  ·  $strategy" to {
                val options = names.map { "固定 · $it" } + if (names.size > 1) listOf("按名称顺序轮询") else emptyList()
                choices("默认路由",options,if (pool.rotation) names.size else names.indexOf(pool.primary)) { i ->
                    update { policy(names.getOrNull(i)) }
                }
            })
            for (role in Role.entries.filter { it.service == service }) {
                rows.add(role.title+"  ·  "+(pool.pinned(role) ?: "跟随默认") to {
                    choices(role.title,listOf("跟随默认")+names,names.indexOf(pool.pinned(role))+1) { i ->
                        update { pin(role,names.getOrNull(i-1)) }
                    }
                })
            }
            for (name in names) rows.add("管理密钥  ·  $name" to {
                AlertDialog.Builder(host).setTitle(name).setMessage("删除后，绑定此密钥的任务将跟随默认路由。")
                    .setNegativeButton("取消",null).setPositiveButton("删除") { _,_ -> update { remove(name) } }.show()
                Unit
            })
        }
        AlertDialog.Builder(host).setTitle(service.title)
            .setItems(rows.map { it.first }.toTypedArray()) { _,i -> rows[i].second() }
            .setNegativeButton("关闭",null).show()
    }
}
