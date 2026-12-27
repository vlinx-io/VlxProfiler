package io.vlinx.profiler.server.api;

import io.vlinx.profiler.server.http.HttpException;
import io.vlinx.profiler.server.http.HttpRequest;
import io.vlinx.profiler.server.http.HttpResponse;
import io.vlinx.profiler.server.http.Router;
import io.vlinx.profiler.server.json.JsonWriter;
import io.vlinx.profiler.server.session.Session;
import io.vlinx.profiler.server.session.SessionManager;
import io.vlinx.profiler.snapshot.ExceptionSiteCursor;
import io.vlinx.profiler.snapshot.MethodTable;
import io.vlinx.profiler.snapshot.StackTree;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Exceptions endpoints: throw sites aggregated by exception class and throw location, plus the
 * captured call stack for an individual site.
 *
 * <h2>Why exceptions are aggregated at collection time</h2>
 *
 * <p>Frameworks frequently throw thousands of {@code NoSuchMethodException} or
 * {@code ClassNotFoundException} instances per second during class loading. Recording every throw
 * as a raw event would rapidly exhaust snapshot buffers, so events are aggregated in-agent by site.
 *
 * <h2>Rate-limiting accounting</h2>
 *
 * <p>Responses report {@code seen} (total throws observed) alongside {@code dropped} (throws
 * skipped due to rate limiting) up front so rate-limited samples are never mistaken for complete counts.
 */
public final class ExceptionsApi {

    private static final int DEFAULT_LIMIT = 200;

    private final SessionManager sessions;

    public ExceptionsApi(SessionManager sessions) {
        this.sessions = sessions;
    }

    public void register(Router router) {
        router.get("/api/sessions/{id}/exceptions", this::list);
        router.get("/api/sessions/{id}/exceptions/{index}", this::detail);
    }

    /**
     * Lists aggregated exception throw sites.
     *
     * <p>{@code sort=count} orders by total throw count (default), while {@code sort=uncaught}
     * orders by uncaught count to highlight genuine failures over caught control-flow exceptions.
     */
    private HttpResponse list(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        String sort = request.query("sort", "count");
        String keyword = request.query("q", "").trim().toLowerCase(Locale.ROOT);
        int limit = clamp(request.queryInt("limit", DEFAULT_LIMIT), 1, 20_000);

        JsonWriter w = new JsonWriter(1 << 15);
        synchronized (session.lock()) {
            ExceptionSiteCursor sites = session.reader().exceptionSites();
            Names names = Names.of(session);

            List<Integer> ids = new ArrayList<>();
            long totalUncaught = 0;
            for (int i = 0; i < sites.count(); i++) {
                totalUncaught += sites.uncaughtCountAt(i);
                if (!keyword.isEmpty()
                        && !sites.exceptionClassAt(i).toLowerCase(Locale.ROOT).contains(keyword)
                        && !sites.throwSiteAt(i).toLowerCase(Locale.ROOT).contains(keyword)) {
                    continue;
                }
                ids.add(i);
            }
            if ("uncaught".equals(sort)) {
                ids.sort((a, b) -> Long.compare(sites.uncaughtCountAt(b),
                        sites.uncaughtCountAt(a)));
            }

            w.beginObject();
            writeAccounting(w, session);
            w.field("siteCount", sites.count());
            w.field("matched", ids.size());
            w.field("totalCount", sites.totalCount());
            w.field("totalUncaught", totalUncaught);
            w.name("sites").beginArray();
            for (int i = 0; i < ids.size() && i < limit; i++) {
                w.beginObject();
                writeSite(w, sites, names, ids.get(i));
                w.endObject();
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    /** Returns details for a single throw site, including the call stack captured on its first occurrence. */
    private HttpResponse detail(HttpRequest request) {
        Session session = sessions.require(request.pathParam("id"));
        int index = parseIndex(request.pathParam("index"));

        JsonWriter w = new JsonWriter(1 << 14);
        synchronized (session.lock()) {
            ExceptionSiteCursor sites = session.reader().exceptionSites();
            if (index < 0 || index >= sites.count()) {
                throw HttpException.notFound("Exception site not found: " + request.pathParam("index"));
            }
            Names names = Names.of(session);
            MethodTable methods = session.reader().methods();
            StackTree stacks = session.reader().stacks();

            w.beginObject();
            writeSite(w, sites, names, index);
            w.name("stack").beginArray();
            int stackId = sites.stackIdAt(index);
            if (stackId >= 0) {
                for (int methodId : stacks.walkStack(stackId)) {
                    w.beginObject();
                    w.field("className", methods.dottedClassName(methodId));
                    w.field("methodName", methods.methodName(methodId));
                    w.field("signature", methods.signature(methodId));
                    w.field("sourceFile", methods.sourceFile(methodId));
                    w.endObject();
                }
            }
            w.endArray();
            w.endObject();
        }
        return HttpResponse.json(w);
    }

    private static void writeSite(JsonWriter w, ExceptionSiteCursor sites, Names names, int i) {
        w.field("index", i);
        w.field("exceptionClass", sites.exceptionClassAt(i));
        w.field("throwSite", sites.throwSiteAt(i));
        w.field("sourceFile", sites.sourceFileAt(i));
        w.field("location", sites.locationAt(i));
        w.field("count", sites.countAt(i));
        w.field("uncaughtCount", sites.uncaughtCountAt(i));
        w.field("firstNanos", sites.firstNanosAt(i));
        w.field("lastNanos", sites.lastNanosAt(i));
        w.field("hasStack", sites.stackIdAt(i) >= 0);
        w.field("stackTop", names.stackTop(sites.stackIdAt(i)));
    }

    /**
     * Writes collection accounting counters: total observed, rate-limit drops, capacity overflows, and rate cap.
     */
    private static void writeAccounting(JsonWriter w, Session session) {
        String enabled = session.meta().get("exceptions.enabled");
        w.field("enabled", "true".equals(enabled));
        w.field("seen", session.meta().getLong("exceptions.seen", 0));
        w.field("dropped", session.meta().getLong("exceptions.dropped", 0));
        w.field("overCapacity", session.meta().getLong("exceptions.overCapacity", 0));
        w.field("maxPerSecond", session.meta().getLong("exceptions.maxPerSecond", 0));
    }

    private static int parseIndex(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (RuntimeException e) {
            throw HttpException.notFound("Exception site index is not an integer: " + raw);
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Resolves top-of-stack method display names, cached per session. */
    private static final class Names {

        private final MethodTable methods;
        private final StackTree stacks;

        private Names(MethodTable methods, StackTree stacks) {
            this.methods = methods;
            this.stacks = stacks;
        }

        static Names of(Session session) {
            return session.cached("exceptions.names",
                    () -> new Names(session.reader().methods(), session.reader().stacks()));
        }

        String stackTop(int stackId) {
            if (stackId < 0) {
                return "";
            }
            int[] frames = stacks.walkStack(stackId);
            return frames.length == 0 ? "" : methods.displayName(frames[0]);
        }
    }
}
