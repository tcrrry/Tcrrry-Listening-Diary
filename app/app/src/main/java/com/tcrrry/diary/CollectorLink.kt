package com.tcrrry.diary

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.*
import kotlinx.coroutines.*

/** Foreground-only request/reply tracking. A received batch, rather than a sent request, confirms success. */
internal class CollectorLink(private val context:Context,private val scope:CoroutineScope,private val changed:()->Unit) {
    companion object {
        const val ACTION="com.tcrrry.listeningdiary.app.REQUEST_SYNC"
        const val PERMISSION="com.tcrrry.listeningdiary.app.permission.REQUEST_SYNC"
        const val WAIT_MS=12000L
        const val STALE_MS=20000L
    }
    private val prefs=context.getSharedPreferences("diary",Context.MODE_PRIVATE)
    private var watching:Job?=null
    private var requesting:Job?=null
    private var epoch=0
    private var awaiting:Long?=null
    private var observedSerial=serial()
    var transferred by mutableLongStateOf(0L);private set
    var remaining by mutableLongStateOf(-1L);private set
    private fun readProgress(){
        transferred=prefs.getLong("transfer_rows",0L)
        remaining=prefs.getLong("transfer_remaining",-1L)
    }
    var syncing by mutableStateOf(false);private set
    var status by mutableStateOf<String?>(null);private set
    var lastSync by mutableLongStateOf(prefs.getLong("last_sync",0L));private set
    private fun serial()=prefs.getLong("sync_serial",0)
    private fun send(){
        BridgeIdentity.restoreAccess(context)
        context.sendBroadcast(Intent(ACTION).setPackage(BridgeIdentity.HOST).apply{clipData=ClipData.newRawUri("diary records",BridgeIdentity.URI)}
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
    }
    private var continuation:Job?=null
    private fun hasRows()=prefs.getBoolean("collector_has_rows",false)
    fun received(){
        val now=serial()
        lastSync=prefs.getLong("last_sync",lastSync)
        if(now==observedSerial||now==awaiting)return
        observedSerial=now
        readProgress()
        awaiting=null
        continuation?.cancel()
        // Collector 1.0.2 stops after 4/32 batches. Wait for an empty span AND event batch.
        syncing=hasRows()
        status=if(syncing)"正在补传听歌记录…" else "已收到采集器更新"
        if(syncing)continuation=scope.launch {
            delay(1500)
            if(serial()==now && hasRows())request()
        }
        requesting?.cancel();requesting=null
    }
    fun start(approved:Boolean){
        if(watching?.isActive==true)return
        watching=scope.launch {
            var seen=serial()
            var lastAttempt=android.os.SystemClock.elapsedRealtime()
            while(isActive){
                delay(2000);val now=serial()
                if(now!=seen){seen=now;received();changed()}
                val elapsed=android.os.SystemClock.elapsedRealtime()
                val age=System.currentTimeMillis()-prefs.getLong("last_sync",0)
                if(approved&&!syncing&&age>=STALE_MS&&elapsed-lastAttempt>=STALE_MS){lastAttempt=elapsed;request()}
            }
        }
        if(approved)request()
    }
    fun request(approve:suspend ()->Unit={}){
        continuation?.cancel();requesting?.cancel();val ticket=++epoch;val before=serial();awaiting=before
        readProgress()
        syncing=true;status=if(hasRows())"正在补传听歌记录…" else "正在请求采集器同步…"
        requesting=scope.launch {
            try {
                approve();send()
                repeat((WAIT_MS/500).toInt()){step->
                    delay(500)
                    if(serial()!=before){changed();received();return@launch}
                    // A receiver may still be registering as AM++ resumes. Retry only this bounded foreground request.
                    if(step==3||step==11)send()
                }
                changed();status="暂未收到采集器回应，已有记录已保留。AM++ 被关闭时插件无法回应，请点下方按钮打开 AM++ 并确认采集器已启用；返回后自动补同步"
            }catch(e:CancellationException){throw e}
            catch(e:Exception){status="连接未完成，请确认 AM++ 和采集插件已安装启用后重试"}
            finally{if(ticket==epoch && awaiting!=null){syncing=false;awaiting=null}}
        }
    }
    fun stop(){epoch++;continuation?.cancel();continuation=null;awaiting=null;watching?.cancel();watching=null;requesting?.cancel();requesting=null;syncing=false;status=null}
}
