package com.aaronzandman.companion

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * SAP import. You sign in, then open your call list (the button jumps to the Service Technician team list). Companion
 * reads only responses that carry call data (OrderId) and adds them to your history, filtered by your saved districts and
 * order types — your login is never read, because it isn't call data. Capture runs the whole time; the session is kept.
 */
@SuppressLint("SetJavaScriptEnabled", "SetTextI18n", "AddJavascriptInterface")
class SapActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var bigBtn: Button
    private val h = Handler(Looper.getMainLooper())

    private enum class Mode { SIGN_IN, IMPORTING, DONE }
    @Volatile private var mode = Mode.SIGN_IN
    private var found = 0
    private var added = 0

    private val GREEN = Color.parseColor("#0B6E4F")
    private val MUTED = Color.parseColor("#5F6B7A")
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun base() = Sap.url(this).substringBefore("#")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = GREEN
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#F2F4F6")) }
        root.addView(TextView(this).apply {
            text = "SAP import"; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE); setBackgroundColor(GREEN); setPadding(dp(14), dp(12), dp(14), dp(12))
        })
        status = TextView(this).apply { textSize = 14f; setTextColor(MUTED); setPadding(dp(12), dp(8), dp(12), dp(8)) }
        root.addView(status)
        web = WebView(this)
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        bigBtn = btn("Go to my team call list", true) { toTeamList() }
        root.addView(bigBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(8), dp(2), dp(8), dp(2)) })
        root.addView(btn("Done", false) { commit(); finish() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(8), dp(2), dp(8), dp(8)) })
        setContentView(root)

        setupWeb()
        status.text = "Sign in, then open your call list (or tap the button below). Calls import on their own. Your login is never read."
        web.loadUrl(base())
    }

    private fun setupWeb() {
        web.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
            useWideViewPort = true; loadWithOverviewMode = true; mediaPlaybackRequiresUserGesture = false
            userAgentString = "Mozilla/5.0 (Linux; Android 16; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(web, true) }
        web.addJavascriptInterface(Bridge(), "__SAP")
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, u: String?, f: android.graphics.Bitmap?) { web.evaluateJavascript(HOOK, null) }
            override fun onPageFinished(v: WebView, u: String?) {
                web.evaluateJavascript(HOOK, null)
                if (u != null && u.contains("flpassociateapps.publix.com")) {
                    mode = Mode.IMPORTING; runOnUiThread { bigBtn.visibility = Button.VISIBLE; updateStatus() }
                    // Signed in and on the launchpad: open the team call list on its own, once.
                    if (!autoStarted && !u.contains("ZFIELDTECH")) { autoStarted = true; h.postDelayed({ toTeamList() }, 1500) }
                }
            }
        }
    }

    private var autoStarted = false
    /** Opens the Service Technician monitor and auto-taps Team Queue (and dismisses the truncation alert). */
    private fun toTeamList() {
        mode = Mode.IMPORTING
        if (!web.url.orEmpty().contains("ZFIELDTECH")) web.loadUrl(base() + Sap.MONITOR)
        runOnUiThread { bigBtn.text = "Loading team calls…"; updateStatus() }
        // The app loads async; keep nudging the auto-open path (searches every frame by text) until data arrives.
        val js = autoJs()
        for (d in longArrayOf(1500, 3000, 5000, 8000, 12000)) h.postDelayed({ web.evaluateJavascript(js, null) }, d)
    }

    // All orders seen this session (deduped by order number), before filtering. The whole call list is replaced from this.
    private val buffer = LinkedHashMap<String, JSONObject>()
    @Volatile private var committed = false

    inner class Bridge {
        @JavascriptInterface fun cap(json: String) {
            try {
                val res = JSONObject(json).optString("res")
                if (!res.contains("OrderId")) return
                var changed = false
                for (o in Sap.parse(res)) { val k = o.optString("order"); if (!buffer.containsKey(k)) changed = true; buffer[k] = o }
                if (changed) {
                    found = buffer.size; added = Sap.filtered(this@SapActivity, buffer.values.toList()).size
                    // Auto-finish once the data stops arriving (hands-off flow); replaces the whole list.
                    h.removeCallbacksAndMessages("idle")
                    runOnUiThread { updateStatus(); h.postAtTime({ commit() }, "idle", android.os.SystemClock.uptimeMillis() + 7000) }
                }
            } catch (_: Exception) {}
        }
    }

    /** Replaces the entire call list with this session's SAP orders (filtered). Safe: never wipes on an empty pull. */
    private fun commit() {
        if (committed || buffer.isEmpty()) return
        committed = true
        val (kept, seen) = Sap.replace(this, buffer.values.toList())
        runOnUiThread { status.text = "Done — $kept call(s) from SAP ($seen seen). Opening Route Planner…"; Toast.makeText(this, "Call list replaced: $kept calls", Toast.LENGTH_LONG).show() }
        // Hand the new list straight to the Route Planner, replacing its list too.
        try { DispatchParser.overrideLink(this)?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } catch (_: Exception) {}
    }

    private fun updateStatus() {
        val d = Sap.districts(this); val t = Sap.types(this)
        val filt = (if (d.isEmpty()) "all districts" else d.sorted().joinToString("/")) + " · " + (if (t.isEmpty()) "all types" else t.sorted().joinToString("/"))
        status.text = if (found == 0) "Sign in, then open your call list. Importing automatically · $filt"
            else "$added call(s) to keep ($found seen) · $filt · replaces your whole list when done"
    }

    override fun onPause() { super.onPause(); CookieManager.getInstance().flush() }
    override fun onDestroy() { h.removeCallbacksAndMessages(null); super.onDestroy() }
    override fun onBackPressed() { if (web.canGoBack() && mode == Mode.SIGN_IN) web.goBack() else super.onBackPressed() }

    private fun btn(t: String, primary: Boolean, on: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 14f; setOnClickListener { on() }; minHeight = dp(46); gravity = Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else GREEN)
        background = if (primary) GradientDrawable().apply { setColor(GREEN); cornerRadius = dp(10).toFloat() }
                    else GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(10).toFloat(); setStroke(dp(1), GREEN) }
    }

    /** Auto-open by TEXT: walk the user's saved path (e.g. PTS Service Tech → Field Service → Team Queue),
     *  finding each label across EVERY frame (the launchpad runs the app in an iframe), clicking it, waiting to
     *  settle. Steps already past are skipped; OK alerts are dismissed throughout. User-editable in Settings. */
    private fun autoJs(): String {
        val arr = org.json.JSONArray(Sap.autoPath(this)).toString()
        return """
        (function(){ if(window.__sapauto) return; window.__sapauto=true;
          var targets=$arr;
          function docs(d,depth,out){ if(!d||depth>5) return; out.push(d); var fr; try{ fr=d.querySelectorAll('iframe,frame'); }catch(e){ return; }
            for(var i=0;i<fr.length;i++){ try{ var cd=fr[i].contentDocument||(fr[i].contentWindow&&fr[i].contentWindow.document); if(cd) docs(cd,depth+1,out); }catch(e){} } }
          var SEL='a,button,[role=button],[role=tab],[role=link],[role=listitem],li,.sapMBtn,.sapMBtnContent,.sapMITBItem,.sapMObjLItem,.sapUshellTile,.sapMGT,.sapMGTileContent,bdi,span,div';
          function okDismiss(){ var ds=[]; docs(document,0,ds); ds.forEach(function(d){ try{ Array.prototype.slice.call(d.querySelectorAll('button,.sapMBtn,.sapMBtnContent,bdi')).forEach(function(b){ if(((b.innerText||b.textContent)||'').trim()==='OK'){ (b.closest('.sapMBtn')||b).click(); } }); }catch(e){} }); }
          function fire(el){ ['pointerover','pointerdown','mousedown','mouseup','click'].forEach(function(t){ try{ el.dispatchEvent(new MouseEvent(t,{bubbles:true,cancelable:true,view:window})); }catch(e){} }); try{ el.click(); }catch(e){} }
          function find(T){ var base=(''+T).replace(/[.\u2026\s]+${'$'}/,'').trim().toLowerCase(); if(!base) return null; var ds=[]; docs(document,0,ds); var best=null,bestN=1e9;
            for(var k=0;k<ds.length;k++){ var nodes; try{ nodes=ds[k].querySelectorAll(SEL); }catch(e){ continue; }
              for(var i=0;i<nodes.length;i++){ var n=nodes[i]; try{ if(n.offsetParent===null&&n.getClientRects().length===0) continue; }catch(e){}
                var tx=((n.innerText||n.textContent||'')+'').trim(); if(!tx||tx.length>60) continue; var txn=tx.replace(/[.\u2026]+${'$'}/,'').trim().toLowerCase();
                var hit=(txn===base)||(txn.indexOf(base)===0)||(base.indexOf(txn)===0)||(base.length>=4&&txn.indexOf(base)>=0);
                if(hit){ var cnt=n.getElementsByTagName('*').length; if(cnt<bestN){ bestN=cnt; best=n; } } } }
            return best; }
          var i=0;
          function step(){ okDismiss(); if(i>=targets.length) return; var t=targets[i], last=(i===targets.length-1), tries=0, max=last?60:18;
            (function wait(){ okDismiss(); var el=find(t); if(el){ fire(el); i++; setTimeout(step, last?2200:1800); return; }
              if(++tries>max){ if(!last){ i++; setTimeout(step,80); } return; } setTimeout(wait,250); })(); }
          step();
          var n=0, iv=setInterval(function(){ okDismiss(); if(++n>25) clearInterval(iv); },1200);
        })();
        """.trimIndent()
    }

    companion object {
        /** Capture OrderId responses from the top window AND every same-origin iframe (the launchpad runs the app
         *  in an iframe, where the team-queue data actually loads), re-sweeping as frames appear. */
        private val HOOK = """
          (function(){ var TOP=window; if(TOP.__sapcap){ try{ TOP.__sapSweep&&TOP.__sapSweep(); }catch(e){} return; } TOP.__sapcap=true; var B=window.__SAP;
            function send(t){ try{ if(t&&t.indexOf('OrderId')>=0) B&&B.cap(JSON.stringify({res:String(t).slice(0,900000)})); }catch(e){} }
            function install(win,doc){ try{ if(!win||win.__sapIn) return; win.__sapIn=1; }catch(e){ return; }
              try{ var of=win.fetch; if(of) win.fetch=function(){ return of.apply(this,arguments).then(function(r){ try{ r.clone().text().then(send); }catch(e){} return r; }); }; }catch(e){}
              try{ var XP=win.XMLHttpRequest&&win.XMLHttpRequest.prototype; if(XP&&!XP.__sapX){ XP.__sapX=1; var sn=XP.send;
                XP.send=function(){ var s=this; try{ s.addEventListener('load',function(){ try{ send(s.responseText); }catch(e){} }); }catch(e){} return sn.apply(this,arguments); }; } }catch(e){} }
            function sweep(){ try{ install(TOP,document); }catch(e){} var fr; try{ fr=document.querySelectorAll('iframe,frame'); }catch(e){ fr=[]; }
              for(var i=0;i<fr.length;i++){ (function(f){ try{ var w=f.contentWindow,d=f.contentDocument||(w&&w.document); if(w&&d){ install(w,d);
                try{ var nf=d.querySelectorAll('iframe,frame'); for(var j=0;j<nf.length;j++){ var w2=nf[j].contentWindow,d2=nf[j].contentDocument||(w2&&w2.document); if(w2&&d2) install(w2,d2); } }catch(e){} } }catch(e){} })(fr[i]); } }
            TOP.__sapSweep=sweep; sweep(); setInterval(sweep,1500);
          })();
        """.trimIndent()
    }
}
