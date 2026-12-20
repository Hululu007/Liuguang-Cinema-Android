package cn.liuguang.cinema.catalog

import cn.liuguang.cinema.data.hasSiteMarker
import cn.liuguang.cinema.data.singleTransmission
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** A component may cache its OkHttpClient during init. Its client identifies
 * this runtime and normally a site. Each new Call captures the actual
 * request's transport, including its Binder and single-submission policy. */
internal class DirectoryTransport {
    internal class Expired : IllegalStateException(RETRY)
    internal class ExpiredCall : IOException(RETRY)

    private val tickets = WeakHashMap<Call,WeakReference<Scope>>()

    fun open(site: String, base: OkHttpClient, route: Interceptor = DIRECT, singleAttempt: Boolean = false,
             mapped: Boolean = false): Scope {
        require(site.isNotBlank())
        require(!mapped || route !== DIRECT)
        check(local.get() == null)
        val strict = if (singleAttempt) base.newBuilder().singleTransmission().addInterceptor(route).build() else null
        return Scope(this,site,facade(site,base),Route(base,route,strict,mapped)).also(local::set)
    }

    // Only the synchronous, loader-wide Init can acquire a shared template.
    // Normal spider construction and callbacks always get a site-bound client.
    fun bootstrap(task: () -> Unit) {
        val scope = current()?.takeIf { it.owner === this } ?: throw Expired()
        check(initializing.get() == null)
        initializing.set(scope to facade(scope.site,scope.base,archive = true))
        try { task() } finally { initializing.remove() }
    }

    private fun facade(site: String,base: OkHttpClient,archive: Boolean = false): OkHttpClient {
        // Share connection and executor resources, never the host's queues.
        val dispatcher = Dispatcher(base.dispatcher.executorService).apply {
            maxRequests = base.dispatcher.maxRequests
            maxRequestsPerHost = base.dispatcher.maxRequestsPerHost
        }
        synchronized(managed) { managed[dispatcher] = Unit }
        return base.newBuilder().dispatcher(dispatcher)
            .eventListenerFactory { call -> issued(site,call,archive) }
            .addInterceptor { chain ->
                val scope = synchronized(tickets) { tickets[chain.call()]?.get() } ?: throw ExpiredCall()
                if (scope.site != site && !archive) throw ExpiredCall()
                scope.execute(chain,archive)
            }.build()
    }

    // OkHttp constructs the listener at newCall, on the issuing thread, before
    // enqueue() can transfer execution to an unrelated dispatcher thread.
    private fun issued(site: String, call: Call, archive: Boolean): EventListener {
        val scope = local.get()?.takeIf { it.owner === this && (archive || it.site == site) && it.active } ?: throw Expired()
        // Reject a private request before it becomes visible to the SDK's
        // dispatcher. Recheck at execution in case an interceptor changed it.
        if (archive && !scope.portableRequest(call.request())) throw ExpiredCall()
        val ticket = WeakReference(scope)
        synchronized(tickets) { tickets[call] = ticket }
        return object : EventListener() {
            override fun callStart(call: Call) {
                if (ticket.get()?.track(call) != true) call.cancel()
            }
            override fun canceled(call: Call) { ticket.get()?.cancelGuarded(call) }
            private fun finish(call: Call) {
                ticket.get()?.finished(call)
                synchronized(tickets) { tickets.remove(call) }
            }
            override fun callEnd(call: Call) = finish(call)
            override fun callFailed(call: Call, ioe: IOException) = finish(call)
        }
    }

    internal class Route(val base: OkHttpClient,val interceptor: Interceptor,val strict: OkHttpClient?,val mapped: Boolean)

    internal class Scope(
        val owner: DirectoryTransport?, val site: String, val client: OkHttpClient,
        @Volatile private var route: Route?
    ) : AutoCloseable {
        private val calls = mutableSetOf<Call>()
        private val guarded = mutableMapOf<Call,Call>()
        val active get() = route != null
        val base get() = route?.base ?: throw Expired()
        fun portableRequest(request: Request) = route?.let { portable(request,it.mapped) } == true

        @Synchronized fun track(call: Call): Boolean {
            if (!active || local.get()?.let { it !== this } == true) return false
            return calls.add(call)
        }

        @Synchronized fun finished(call: Call) { calls.remove(call) }
        @Synchronized fun owns(call: Call) = active && call in calls
        @Synchronized fun submitted(): List<Call> = (calls + guarded.keys).toList()

        fun cancelGuarded(parent: Call) {
            val delegate = synchronized(this) { guarded[parent] }
            delegate?.cancel()
        }

        private fun submit(client: OkHttpClient, chain: Interceptor.Chain): Response {
            val parent = chain.call()
            val delegate = client.newBuilder().eventListener(object : EventListener() {
                private fun finish(call: Call) {
                    synchronized(this@Scope) { guarded.remove(parent,call) }
                }
                override fun callEnd(call: Call) = finish(call)
                override fun callFailed(call: Call, ioe: IOException) = finish(call)
            }).build().newCall(chain.request())
            synchronized(this) {
                if (!active || parent.isCanceled()) throw ExpiredCall()
                guarded[parent] = delegate
            }
            return delegate.execute()
        }

        fun execute(chain: Interceptor.Chain, archive: Boolean): Response {
            val current = route ?: throw ExpiredCall()
            if (chain.call().isCanceled() || local.get()?.let { it !== this } == true) throw ExpiredCall()
            // An archive client can be rebuilt by any site, including on
            // the return path. Never proceed through its cookie jar, cache,
            // authenticators or application interceptors, even at site one.
            if (archive && !portable(chain.request(),current.mapped)) throw ExpiredCall()
            val delegate = current.strict ?: if (archive)
                current.base.newBuilder().addInterceptor(current.interceptor).build() else null
            val response = if (delegate == null) current.interceptor.intercept(chain) else submit(delegate,chain)
            if (active && !chain.call().isCanceled()) return response
            response.close()
            throw ExpiredCall()
        }

        /** Revoke synchronously, cancel network work away from Binder. */
        @Synchronized fun revoke(): List<Call> {
            route = null
            return (calls + guarded.values).toList().also { calls.clear(); guarded.clear() }
        }

        override fun close() {
            if (local.get() === this) local.remove()
            revoke().forEach(Call::cancel)
        }
    }

    companion object {
        private const val RETRY = "目录网络会话已结束，请重新发起请求"
        private val local = ThreadLocal<Scope>()
        private val initializing = ThreadLocal<Pair<Scope,OkHttpClient>>()
        // A weak marker only. It cannot hand out a client, session or Binder.
        private val managed = WeakHashMap<Dispatcher,Unit>()
        private val DIRECT = Interceptor { it.proceed(it.request()) }
        private val ordinary = setOf("accept","accept-language","accept-encoding","content-type","content-length",
            "range","user-agent","cache-control","connection")

        private fun portable(request: Request, mapped: Boolean): Boolean {
            val url = request.url
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.toString().hasSiteMarker()) return false
            for ((key,value) in request.headers) {
                if (key.equals("Cookie",true)) {
                    // Only the current Binder can validate this exact opaque
                    // reference. Neither raw cookies nor a second field travel.
                    if (!mapped || request.headers("Cookie").size != 1 || SiteCookiePolicy.reference(value) != value) return false
                    continue
                }
                if (value.hasSiteMarker()) return false
                if (key.lowercase() in ordinary) continue
                if (!key.equals("Referer",true) && !key.equals("Origin",true)) return false
                val origin = value.toHttpUrlOrNull() ?: return false
                if (origin != url.newBuilder().encodedPath("/").query(null).fragment(null).build()) return false
            }
            return true
        }

        // Keep the public compatibility entry point thread-local. Production
        // requests use open() with a verified site and a revocable route.
        @JvmStatic fun install(client: OkHttpClient?) {
            val previous = local.get()
            if (previous?.owner != null) throw Expired()
            previous?.close()
            if (client != null) local.set(Scope(null,"",client,Route(client,DIRECT,null,false)))
        }

        @JvmStatic fun client(): OkHttpClient {
            val scope = current() ?: throw Expired()
            return initializing.get()?.takeIf { it.first === scope }?.second ?: scope.client
        }

        @JvmStatic fun cancelManaged(client: OkHttpClient?, tag: String?): Boolean {
            if (client == null) {
                val scope = current()?.takeIf { it.owner != null } ?: return false
                for (call in scope.submitted()) {
                    if (tag == null || tag == call.request().tag()) call.cancel()
                }
                return true
            }
            val dispatcher = client.dispatcher
            if (!synchronized(managed) { dispatcher in managed }) return false
            val scope = current() ?: return true
            for (call in dispatcher.queuedCalls() + dispatcher.runningCalls()) {
                if (scope.owns(call) && (tag == null || tag == call.request().tag())) call.cancel()
            }
            return true
        }

        fun current(): Scope? = local.get()?.takeIf { it.active }

        @JvmStatic fun bind(task: Runnable): Runnable {
            val scope = local.get()
            return Runnable {
                if (scope == null || scope.active) dispatch(scope,task)
            }
        }

        fun dispatch(scope: Scope?, task: Runnable) {
            val previous = local.get()
            if (scope == null || !scope.active) local.remove() else local.set(scope)
            try { task.run() } finally {
                if (previous == null || !previous.active) local.remove() else local.set(previous)
            }
        }
    }
}
