// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.Urlfrontier;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Builder;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.BatchAck;
import crawlercommons.urlfrontier.Urlfrontier.BlockQueueParams;
import crawlercommons.urlfrontier.Urlfrontier.Boolean;
import crawlercommons.urlfrontier.Urlfrontier.CountUrlParams;
import crawlercommons.urlfrontier.Urlfrontier.CrawlLimitParams;
import crawlercommons.urlfrontier.Urlfrontier.DiscoveredBatch;
import crawlercommons.urlfrontier.Urlfrontier.DiscoveredURLItem;
import crawlercommons.urlfrontier.Urlfrontier.Empty;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.Local;
import crawlercommons.urlfrontier.Urlfrontier.LogLevelParams;
import crawlercommons.urlfrontier.Urlfrontier.PurgeUrlParams;
import crawlercommons.urlfrontier.Urlfrontier.QueueDelayParams;
import crawlercommons.urlfrontier.Urlfrontier.QueueList;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.StringList;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import io.grpc.Context;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.prometheus.client.Counter;
import io.prometheus.client.Summary;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.time.Period;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.LoggerFactory;

public abstract class AbstractFrontierService
        extends crawlercommons.urlfrontier.URLFrontierGrpc.URLFrontierImplBase
        implements Closeable {

    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(AbstractFrontierService.class);

    protected static final Counter getURLs_calls =
            Counter.build()
                    .name("frontier_getURLs_calls_total")
                    .help("Number of times getURLs has been called.")
                    .register();

    protected static final Counter getURLs_urls_count =
            Counter.build()
                    .name("frontier_getURLs_total")
                    .help("Number of URLs returned.")
                    .register();

    protected static final Summary getURLs_Latency =
            Summary.build()
                    .name("frontier_getURLs_latency_seconds")
                    .help("getURLs latency in seconds.")
                    .register();

    protected static final Counter putURLs_calls =
            Counter.build()
                    .name("frontier_putURLs_calls_total")
                    .help("Number of times putURLs has been called.")
                    .register();

    protected static final Counter putDiscovered_calls =
            Counter.build()
                    .name("frontier_putDiscovered_calls_total")
                    .help("Number of times putDiscovered has been called.")
                    .register();

    protected static final Counter putURLs_urls_count =
            Counter.build()
                    .name("frontier_putURLs_total")
                    .help("Number of URLs sent to the Frontier")
                    .register();

    protected static final Counter putURLs_discovered_count =
            Counter.build()
                    .name("frontier_putURLs_discovered_total")
                    .help("Count of discovered URLs sent to the Frontier")
                    .labelNames("discovered")
                    .register();

    protected static final Counter putURLs_alreadyknown_count =
            Counter.build()
                    .name("frontier_putURLs_ignored_total")
                    .help("Number of discovered URLs already known to the Frontier")
                    .register();

    protected static final Counter putURLs_completed_count =
            Counter.build()
                    .name("frontier_putURLs_completed_total")
                    .help("Number of completed URLs")
                    .register();

    // written by setActive on gRPC handler threads, read by getURLs on other
    // threads: volatile for visibility (JVM-level only, not distributed ordering)
    private volatile boolean active = true;

    // written by setDelay on gRPC handler threads, read by the getURLs gate on other threads:
    // volatile for visibility only, not linearized against the per-queue gates
    private volatile int defaultDelayForQueues = 1;

    // used for reporting itself in a cluster setup
    protected final String address;

    // known nodes in a cluster setup
    private List<String> nodes;

    // in memory map of metadata for each queue
    private final ConcurrentInsertionOrderMap<QueueWithinCrawl, QueueInterface> queues =
            new ConcurrentOrderedMap<>();

    protected final ExecutorService readExecutorService;
    protected final ExecutorService writeExecutorService;

    // how many URLs a putURLs stream may have in flight before the server stops
    // reading from it, 0 or less to let the client send as fast as it likes
    protected final int putURLsMaxInFlight;

    // same thing for putDiscovered, counted in batches rather than URLs
    protected final int putDiscoveredMaxInFlight;

    protected AbstractFrontierService(String host, int port) {
        this(Collections.emptyMap(), host, port);
    }

    protected AbstractFrontierService(
            final Map<String, String> configuration, String host, int port) {
        address = host + ":" + port;
        final int availableProcessor = Runtime.getRuntime().availableProcessors();
        LOG.info("Available processor(s) {}", availableProcessor);
        // by default uses 1/4 of the available processors
        final int defaultParallelism = Math.max(availableProcessor / 4, 1);

        final int rthreadNum =
                ParamHelper.getIntegerParameter(
                        configuration, "read.thread.num", defaultParallelism);
        LOG.info("Using {} threads for reading from queues", rthreadNum);
        readExecutorService = Executors.newFixedThreadPool(rthreadNum);

        final int wthreadNum =
                ParamHelper.getIntegerParameter(
                        configuration, "write.thread.num", defaultParallelism);
        writeExecutorService = Executors.newFixedThreadPool(wthreadNum);
        LOG.info("Using {} threads for writing to queues", wthreadNum);

        putURLsMaxInFlight =
                ParamHelper.getIntegerParameter(configuration, "putURLs.max.inflight", 1024);
        if (putURLsMaxInFlight > 0) {
            LOG.info("Limiting putURLs streams to {} URLs in flight", putURLsMaxInFlight);
        }

        putDiscoveredMaxInFlight =
                ParamHelper.getIntegerParameter(configuration, "putDiscovered.max.inflight", 16);
        if (putDiscoveredMaxInFlight > 0) {
            LOG.info(
                    "Limiting putDiscovered streams to {} batches in flight",
                    putDiscoveredMaxInFlight);
        }
    }

    public ConcurrentInsertionOrderMap<QueueWithinCrawl, QueueInterface> getQueues() {
        return queues;
    }

    private boolean closing = false;

    protected boolean isClosing() {
        return closing;
    }

    public int getDefaultDelayForQueues() {
        return defaultDelayForQueues;
    }

    protected List<String> getNodes() {
        return nodes;
    }

    public void setDefaultDelayForQueues(int defaultDelayForQueues) {
        this.defaultDelayForQueues = defaultDelayForQueues;
    }

    protected boolean isActive() {
        return active;
    }

    public String getAddress() {
        return address;
    }

    public void setNodes(List<String> n) {
        nodes = n;
        Collections.sort(nodes);
        LOG.debug(address);
        int pos = 0;
        for (String node : nodes) {
            LOG.info("Node {}: {}", pos, node);
            pos++;
        }
    }

    public void createOrCleanDirectory(String path) {
        try {
            File file = new File(path);
            if (file.isDirectory()) {
                FileUtils.cleanDirectory(file);
            } else {
                FileUtils.forceMkdir(file);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void listCrawls(
            crawlercommons.urlfrontier.Urlfrontier.Local request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.StringList>
                    responseObserver) {

        Set<String> crawlIDs = new HashSet<>();

        Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                getQueues().entrySet().iterator();

        while (iterator.hasNext()) {
            Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();
            crawlIDs.add(e.getKey().getCrawlid());
        }

        responseObserver.onNext(StringList.newBuilder().addAllValues(crawlIDs).build());
        responseObserver.onCompleted();
    }

    @Override
    public void deleteCrawl(
            crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage crawlID,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver) {
        long total = -1;

        if (!isClosing()) {
            total = 0;
            final String normalisedCrawlID = CrawlID.normaliseCrawlID(crawlID.getValue());

            final Set<QueueWithinCrawl> toDelete = new HashSet<>();

            for (Entry<QueueWithinCrawl, QueueInterface> e : getQueues().unorderedEntries()) {
                QueueWithinCrawl qwc = e.getKey();
                if (qwc.getCrawlid().equals(normalisedCrawlID)) {
                    toDelete.add(qwc);
                }
            }

            for (QueueWithinCrawl quid : toDelete) {
                QueueInterface q = getQueues().remove(quid);
                if (q != null) {
                    total += q.countActive();
                }
            }
        }
        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(total).build());
        responseObserver.onCompleted();
    }

    @Override
    public void setActive(
            crawlercommons.urlfrontier.Urlfrontier.Active request,
            StreamObserver<Empty> responseObserver) {
        active = request.getState();
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void getActive(Local request, StreamObserver<Boolean> responseObserver) {
        responseObserver.onNext(Boolean.newBuilder().setState(active).build());
        responseObserver.onCompleted();
    }

    protected String provideMissingKey(final String url) {
        String host = url;
        // find protocol part
        int protocolPos = host.indexOf("://");
        if (protocolPos != -1) {
            host = url.substring(protocolPos + 3);
        }

        int port = host.indexOf(":");
        if (port != -1) {
            host = host.substring(0, port);
        }

        int sep = host.indexOf("/");
        if (sep != -1) {
            host = host.substring(0, sep);
        }

        sep = host.indexOf("?");
        if (sep != -1) {
            host = host.substring(0, sep);
        }

        sep = host.indexOf("&");
        if (sep != -1) {
            host = host.substring(0, sep);
        }

        if (host.length() == 0) return null;

        return host;
    }

    @Override
    public void listQueues(
            crawlercommons.urlfrontier.Urlfrontier.Pagination request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.QueueList>
                    responseObserver) {

        long maxQueues = request.getSize();
        long start = request.getStart();

        boolean include_inactive = request.getIncludeInactive();

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        // 100 by default
        if (maxQueues == 0) {
            maxQueues = 100;
        }

        LOG.info(
                "Received request to list queues [size {}; start {}; inactive {}]",
                maxQueues,
                start,
                include_inactive);

        long now = Instant.now().getEpochSecond();
        // position within the queues matching the request, not within the whole map:
        // the client pages by incrementing start by the number of values it received
        long pos = -1;
        int sent = 0;

        crawlercommons.urlfrontier.Urlfrontier.QueueList.Builder list = QueueList.newBuilder();

        // unordered: the ordered view is rotated by getURLs, which would make a queue
        // show up in two consecutive pages or in none
        Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                getQueues().unorderedEntries().iterator();

        while (iterator.hasNext() && sent < maxQueues) {
            Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();

            // check that it is within the right crawlID
            if (!e.getKey().getCrawlid().equals(normalisedCrawlID)) {
                continue;
            }

            // check that it isn't blocked
            if (!include_inactive && e.getValue().getBlockedUntil() >= now) {
                continue;
            }

            // ignore the nextfetchdate
            if (!include_inactive && e.getValue().countActive() == 0) {
                continue;
            }

            pos++;

            if (pos >= start) {
                list.addValues(e.getKey().getQueue());
                sent++;
            }
        }

        // total is left unset: counting every matching queue would mean a full scan
        list.setStart((int) start).setSize(sent).setCrawlID(normalisedCrawlID);

        responseObserver.onNext(list.build());
        responseObserver.onCompleted();
    }

    @Override
    public void blockQueueUntil(BlockQueueParams request, StreamObserver<Empty> responseObserver) {
        if (!isClosing()) {
            QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
            QueueInterface queue = getQueues().get(qwc);
            if (queue != null) {
                // same monitor as the reservation gate: a reservation started after this
                // RPC completes observes the update
                synchronized (queue) {
                    queue.setBlockedUntil(request.getTime());
                }
            }
        }
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void setDelay(QueueDelayParams request, StreamObserver<Empty> responseObserver) {
        if (!isClosing()) {
            if (request.getKey().isEmpty()) {
                setDefaultDelayForQueues(request.getDelayRequestable());
            } else {
                QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
                QueueInterface queue = getQueues().get(qwc);
                if (queue != null) {
                    synchronized (queue) {
                        queue.setDelay(request.getDelayRequestable());
                    }
                }
            }
        }
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    /**
     *
     *
     * <pre>
     * * Delete the queue based on the key in parameter *
     * </pre>
     */
    @Override
    public void deleteQueue(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver) {
        long countActive = -1;
        if (!isClosing()) {
            QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
            QueueInterface q = getQueues().remove(qwc);
            if (q != null) {
                countActive = q.countActive();
            }
        }
        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder()
                        .setValue(countActive)
                        .build());
        responseObserver.onCompleted();
    }

    @Override
    public void getStats(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<Stats> responseObserver) {
        LOG.info("Received stats request");

        final Map<String, Long> s = new HashMap<>();

        int inProc = 0;
        long numQueues = 0;
        long size = 0;
        long completed = 0;
        long activeQueues = 0;

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        // the queues are aggregated as they are iterated over: a frontier can hold
        // millions of them, holding them all in a collection would blow the heap
        final Iterator<QueueInterface> queues;

        // specific queue?
        if (!request.getKey().isEmpty()) {
            QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
            QueueInterface q = getQueues().get(qwc);
            if (q != null) {
                queues = List.of(q).iterator();
            } else {
                // TODO notify an error to the client
                queues = Collections.emptyIterator();
            }
        }
        // all the queues within the crawlID
        else {
            // the iterator is weakly consistent, no risk of
            // ConcurrentModificationException
            queues =
                    getQueues().entrySet().stream()
                            .filter(e -> e.getKey().getCrawlid().equals(normalisedCrawlID))
                            .map(Entry::getValue)
                            .iterator();
        }

        long now = Instant.now().getEpochSecond();

        while (queues.hasNext()) {
            QueueInterface q = queues.next();
            final int inProcForQ = q.getInProcess(now);
            final int activeForQ = q.countActive();
            if (inProcForQ > 0 || activeForQ > 0) {
                activeQueues++;
            }
            inProc += inProcForQ;
            numQueues++;
            size += activeForQ;
            completed += q.getCountCompleted();
        }

        // put count completed as custom stats for now
        // add it as a proper field later?
        s.put("completed", completed);
        // same for active_queues
        s.put("active_queues", activeQueues);

        Stats stats =
                Stats.newBuilder()
                        .setNumberOfQueues(numQueues)
                        .setSize(size)
                        .setInProcess(inProc)
                        .putAllCounts(s)
                        .setCrawlID(normalisedCrawlID)
                        .build();
        responseObserver.onNext(stats);
        responseObserver.onCompleted();
    }

    /** Returned by {@link #tryReserveQueue} when the queue cannot be reserved. */
    static final long RESERVE_FAILED = Long.MIN_VALUE;

    /**
     * In-band marker stored in lastProduced while a send is in flight, so that no other request can
     * reserve the queue regardless of executor scheduling delays. lastProduced is only ever read by
     * this class, is not persisted, and 0 is a legitimate value, hence the sentinels.
     */
    static final long RESERVATION_IN_PROGRESS = Long.MAX_VALUE;

    /**
     * Atomically checks that a queue is eligible for serving URLs (not blocked, crawl limit not
     * reached, politeness delay elapsed, in-process cap not reached, no send already in flight) and
     * reserves it by storing {@link #RESERVATION_IN_PROGRESS} in lastProduced. Callers MUST
     * finalize the reservation with {@link #finalizeReservation}.
     *
     * @return the previous lastProduced value if the queue was reserved, {@link #RESERVE_FAILED}
     *     otherwise
     */
    long tryReserveQueue(QueueInterface queue, long now, int maxURLsPerQueue) {
        synchronized (queue) {
            long previous = queue.getLastProduced();
            // must be checked first: it also guards the delay check below against overflow
            // (RESERVATION_IN_PROGRESS + delay wraps negative)
            if (previous == RESERVATION_IN_PROGRESS) {
                return RESERVE_FAILED;
            }
            if (queue.getBlockedUntil() >= now || queue.isLimitReached()) {
                return RESERVE_FAILED;
            }
            int delay = queue.getDelay();
            if (delay == -1) {
                delay = getDefaultDelayForQueues();
            }
            if (previous + delay >= now || queue.getInProcess(now) >= maxURLsPerQueue) {
                return RESERVE_FAILED;
            }
            queue.setLastProduced(RESERVATION_IN_PROGRESS);
            return previous;
        }
    }

    /**
     * Finalizes a reservation taken with {@link #tryReserveQueue}. Fail-closed: when the send did
     * not complete normally its outcome is unknown (URLs may have been emitted before the
     * exception), so the politeness window is enforced.
     */
    void finalizeReservation(
            QueueInterface queue,
            long reservationTime,
            long previous,
            int sent,
            boolean completedNormally) {
        synchronized (queue) {
            if (queue.getLastProduced() != RESERVATION_IN_PROGRESS) {
                // should never happen: no other writer while the queue is reserved
                return;
            }
            if (completedNormally && sent == 0) {
                queue.setLastProduced(previous);
            } else {
                queue.setLastProduced(reservationTime);
            }
        }
    }

    @Override
    public void getURLs(GetParams request, StreamObserver<URLInfo> responseObserver) {
        // on hold or shutting down
        if (!isActive() || isClosing()) {
            responseObserver.onCompleted();
            return;
        }

        getURLs_calls.inc();

        UUID requestID = UUID.randomUUID();

        Summary.Timer requestTimer = getURLs_Latency.startTimer();

        final int maxQueues;

        // 0 by default
        if (request.getMaxQueues() == 0) {
            maxQueues = Integer.MAX_VALUE;
        } else {
            maxQueues = request.getMaxQueues();
        }

        final int maxURLsPerQueue;

        if (request.getMaxUrlsPerQueue() == 0) {
            maxURLsPerQueue = Integer.MAX_VALUE;
        } else {
            maxURLsPerQueue = request.getMaxUrlsPerQueue();
        }

        final int secsUntilRequestable;

        if (request.getDelayRequestable() == 0) {
            secsUntilRequestable = 30;
        } else {
            secsUntilRequestable = request.getDelayRequestable();
        }

        LOG.info(
                "Received request to get fetchable URLs [max queues {}, max URLs {}, delay {}] {}",
                maxQueues,
                maxURLsPerQueue,
                secsUntilRequestable,
                requestID.toString());

        long start = System.currentTimeMillis();

        // if null -> don't care about a particular crawl
        String crawlID = null;

        // default is an empty string
        if (request.hasCrawlID()) crawlID = request.getCrawlID();

        String key = request.getKey();

        long now = Instant.now().getEpochSecond();

        final SynchronizedStreamObserver<URLInfo> synchStreamObs =
                (SynchronizedStreamObserver<URLInfo>)
                        SynchronizedStreamObserver.wrapping(responseObserver, maxQueues);

        // stop looking for URLs as soon as the client has gone away; with a handler set, gRPC
        // also stops throwing on every onNext once the call is cancelled
        if (responseObserver instanceof ServerCallStreamObserver) {
            ((ServerCallStreamObserver<URLInfo>) responseObserver)
                    .setOnCancelHandler(synchStreamObs::markCancelled);
        }

        // want a specific key only?
        // default is an empty string so should never be null
        if (key != null && key.length() >= 1) {

            // if want a specific queue - must be in a crawlID
            // even the default one

            if (crawlID == null) {
                LOG.error("Want URLs from a specific queue but the crawlID is not set");
                synchStreamObs.onCompleted();
                return;
            }

            QueueWithinCrawl qwc = QueueWithinCrawl.get(key, crawlID);
            QueueInterface queue = getQueues().get(qwc);

            // the queue does not exist
            if (queue == null) {
                synchStreamObs.onCompleted();
                return;
            }

            // atomically check the politeness gate and reserve the queue
            final long previousLastProduced = tryReserveQueue(queue, now, maxURLsPerQueue);
            if (previousLastProduced == RESERVE_FAILED) {
                responseObserver.onCompleted();
                return;
            }

            int totalSent = 0;
            boolean completedNormally = false;
            try {
                totalSent =
                        sendURLsForQueue(
                                queue,
                                qwc,
                                maxURLsPerQueue,
                                secsUntilRequestable,
                                now,
                                synchStreamObs);
                completedNormally = true;
            } finally {
                finalizeReservation(queue, now, previousLastProduced, totalSent, completedNormally);
            }

            responseObserver.onCompleted();

            getURLs_urls_count.inc(totalSent);

            LOG.info(
                    "Sent {} from queue {} in {} msec {}",
                    totalSent,
                    key,
                    (System.currentTimeMillis() - start),
                    requestID.toString());

            requestTimer.observeDuration();

            return;
        }

        final AtomicInteger numQueuesTried = new AtomicInteger();
        final AtomicInteger numQueuesSent = new AtomicInteger();
        final AtomicInteger totalSent = new AtomicInteger();

        QueueWithinCrawl firstCrawlQueue = null;

        if (getQueues().isEmpty()) {
            LOG.info("No queues to get URLs from! {}", requestID.toString());
            responseObserver.onCompleted();
            return;
        }

        // the response is closed by whichever thread finishes last: this one if all the
        // queues have already been served, otherwise the last worker to complete
        final AsyncCompletion completion =
                new AsyncCompletion(
                        () -> {
                            LOG.info(
                                    "Sent {} from {} queue(s) in {} msec; tried {} queues. {}",
                                    totalSent,
                                    numQueuesSent,
                                    (System.currentTimeMillis() - start),
                                    numQueuesTried,
                                    requestID.toString());

                            getURLs_urls_count.inc(totalSent.get());

                            requestTimer.observeDuration();

                            synchStreamObs.onCompleted();
                        });

        // the lap ends when the first queue comes round again; in case it is deleted meanwhile,
        // stop after as many rotations: one per queue, plus the one bringing the first back
        int rotationsLeft = getQueues().size() + 1;

        // gRPC runs the cancel handler only once this method has returned, whereas the context
        // is cancelled as soon as the deadline expires or the client goes away
        final Context callContext = Context.current();

        // stop when the call is cancelled or every token has been taken: the queues submitted
        // from then on could not send anything
        while (numQueuesSent.get() < maxQueues
                && !synchStreamObs.isDone()
                && !callContext.isCancelled()
                && rotationsLeft-- > 0) {

            final QueueInterface currentQueue;
            final QueueWithinCrawl currentCrawlQueue;

            Entry<QueueWithinCrawl, QueueInterface> rotated = getQueues().rotateFirstEntry();
            if (rotated == null) {
                break;
            }
            currentQueue = rotated.getValue();
            currentCrawlQueue = rotated.getKey();

            // to make sure we don't loop over the ones we already processed
            if (firstCrawlQueue == null) {
                firstCrawlQueue = currentCrawlQueue;
            } else if (firstCrawlQueue.equals(currentCrawlQueue)) {
                break;
            }

            // if a crawlID has been specified make sure it matches
            if (crawlID != null && !currentCrawlQueue.getCrawlid().equals(crawlID)) {
                continue;
            }

            // nothing scheduled: don't hand the queue over to the backend. Most queues are in
            // this state late in a crawl, and probing them is what makes getURLs slow
            if (currentQueue.countActive() == 0) {
                continue;
            }

            // atomically check the politeness gate and reserve the queue
            final long previousLastProduced = tryReserveQueue(currentQueue, now, maxURLsPerQueue);
            if (previousLastProduced == RESERVE_FAILED) {
                continue;
            }

            completion.taskStarted();

            try {
                readExecutorService.execute(
                        () -> {
                            int sentForQ = 0;
                            boolean completedNormally = false;
                            try {
                                try {
                                    // the call may have been cancelled or filled while this
                                    // task was waiting in the executor
                                    if (!synchStreamObs.isDone()) {
                                        sentForQ =
                                                sendURLsForQueue(
                                                        currentQueue,
                                                        currentCrawlQueue,
                                                        maxURLsPerQueue,
                                                        secsUntilRequestable,
                                                        now,
                                                        synchStreamObs);
                                    }
                                    completedNormally = true;
                                } finally {
                                    finalizeReservation(
                                            currentQueue,
                                            now,
                                            previousLastProduced,
                                            sentForQ,
                                            completedNormally);
                                }
                                if (sentForQ > 0) {
                                    totalSent.addAndGet(sentForQ);
                                    numQueuesSent.incrementAndGet();
                                }
                            } finally {
                                // even if finalizeReservation throws, these must run or the
                                // response is never closed
                                numQueuesTried.incrementAndGet();
                                completion.taskDone();
                            }
                        });
            } catch (RejectedExecutionException e) {
                // the task never started: release the reservation and undo the counter
                finalizeReservation(currentQueue, now, previousLastProduced, 0, true);
                completion.taskDone();
                LOG.error(
                        "Executor rejected getURLs task for queue {} {}",
                        currentCrawlQueue,
                        requestID,
                        e);
                break;
            }
        }

        // no more queues will be submitted: the response is closed here if every worker
        // has already finished, or by the last one to finish otherwise
        completion.noMoreTasks();
    }

    protected abstract int sendURLsForQueue(
            QueueInterface queue,
            QueueWithinCrawl key,
            int maxURLsPerQueue,
            int secsUntilRequestable,
            long now,
            SynchronizedStreamObserver<URLInfo> responseObserver);

    @Override
    public void setLogLevel(LogLevelParams request, StreamObserver<Empty> responseObserver) {
        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger logger = loggerContext.getLogger(request.getPackage());
        logger.setLevel(Level.toLevel(request.getLevel().toString()));
        LOG.info("Log level for {} set to {}", request.getPackage(), request.getLevel().toString());
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void listNodes(Empty request, StreamObserver<StringList> responseObserver) {

        if (nodes == null) {
            nodes = new ArrayList<>();
        }

        // by default return only this node.
        if (nodes.isEmpty()) {
            nodes.add(this.getAddress());
        }
        responseObserver.onNext(StringList.newBuilder().addAllValues(nodes).build());
        responseObserver.onCompleted();
    }

    /**
     * Caps the number of URLs a stream may have in flight by taking over its inbound flow control:
     * the call starts with a budget of maxInFlight messages and every ack sent releases one more.
     * Without this a client can send faster than the write threads drain and the backlog
     * accumulates on the heap; with it the excess stays on the wire, where HTTP/2 flow control
     * pushes back onto the sender.
     *
     * <p>Returns the observer the acks must be sent through: an ack bypassing it would not
     * replenish the budget and the stream would eventually starve. Observers which do not belong to
     * a gRPC call, as used by the tests, are returned unchanged, as is everything when maxInFlight
     * is 0 or less.
     */
    protected static <V> StreamObserver<V> limitInFlight(
            StreamObserver<V> responseObserver, int maxInFlight) {
        if (maxInFlight <= 0 || !(responseObserver instanceof ServerCallStreamObserver)) {
            return responseObserver;
        }
        final ServerCallStreamObserver<V> call = (ServerCallStreamObserver<V>) responseObserver;
        call.disableAutoRequest();
        call.request(maxInFlight);
        return new StreamObserver<>() {
            @Override
            public void onNext(V value) {
                call.onNext(value);
                // the ack releases one more message from the stream; the client may
                // have gone away in the meantime, which is its problem, not ours
                try {
                    call.request(1);
                } catch (RuntimeException e) {
                    LOG.debug("request() on a terminated call", e);
                }
            }

            @Override
            public void onError(Throwable t) {
                call.onError(t);
            }

            @Override
            public void onCompleted() {
                call.onCompleted();
            }
        };
    }

    @Override
    public StreamObserver<URLItem> putURLs(
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.AckMessage> responseObserver) {

        putURLs_calls.inc();

        StreamObserver<crawlercommons.urlfrontier.Urlfrontier.AckMessage> sso =
                SynchronizedStreamObserver.wrapping(
                        limitInFlight(responseObserver, putURLsMaxInFlight), -1);

        return new StreamObserver<URLItem>() {

            // closes the response once the client has stopped sending and every item
            // handed to the write executor has been acked
            final AsyncCompletion completion = new AsyncCompletion(sso::onCompleted);

            @Override
            public void onNext(URLItem value) {
                String url;
                if (value.hasDiscovered()) {
                    url = value.getDiscovered().getInfo().getUrl();
                } else {
                    url = value.getKnown().getInfo().getUrl();
                }

                final Builder ack = AckMessage.newBuilder();
                if (value.getID() == null || value.getID().isEmpty()) {
                    ack.setID(url);
                } else {
                    ack.setID(value.getID());
                }

                // do not add new stuff if we are in the process of closing
                if (isClosing()) {
                    sso.onNext(ack.setStatus(Status.FAIL).build());
                    return;
                }

                completion.taskStarted();

                try {
                    writeExecutorService.execute(
                            () -> {
                                try {
                                    final Status status = putURLItem(value);
                                    LOG.debug("putURL -> {} got status {}", url, status);
                                    final AckMessage ackedMessage = ack.setStatus(status).build();
                                    sso.onNext(ackedMessage);
                                } finally {
                                    // whatever happens the item must be released or the
                                    // response is never closed
                                    completion.taskDone();
                                }
                            });
                } catch (RejectedExecutionException e) {
                    // the task never started: tell the client instead of leaving it waiting
                    LOG.error("Executor rejected putURLs task for {}", url, e);
                    sso.onNext(ack.setStatus(Status.FAIL).build());
                    completion.taskDone();
                }
            }

            @Override
            public void onError(Throwable t) {
                if (t instanceof StatusRuntimeException) {
                    // ignore messages about the client having cancelled
                    if (((StatusRuntimeException) t)
                            .getStatus()
                            .getCode()
                            .equals(io.grpc.Status.Code.CANCELLED)) {
                        return;
                    }
                }
                LOG.error("Error reported {}", t.getMessage());
            }

            @Override
            public void onCompleted() {
                // will this ever get called if the client is constantly streaming?
                // the response is closed here if all the work for this stream has already
                // ended, or by the last item to be acked otherwise
                completion.noMoreTasks();
            }
        };
    }

    /**
     * logic for handling an individual item, returns a status indicating whether the addition has
     * succeeded
     */
    protected abstract AckMessage.Status putURLItem(URLItem value);

    @Override
    public StreamObserver<DiscoveredBatch> putDiscovered(
            StreamObserver<BatchAck> responseObserver) {

        putDiscovered_calls.inc();

        final StreamObserver<BatchAck> sso =
                SynchronizedStreamObserver.wrapping(
                        limitInFlight(responseObserver, putDiscoveredMaxInFlight), -1);

        return new StreamObserver<>() {

            // closes the response once the client has stopped sending and every batch
            // handed to the write executor has been acked
            final AsyncCompletion completion = new AsyncCompletion(sso::onCompleted);

            @Override
            public void onNext(DiscoveredBatch batch) {

                final BatchAck.Builder ack = BatchAck.newBuilder().setID(batch.getID());

                // do not add new stuff if we are in the process of closing
                if (isClosing()) {
                    for (int i = 0; i < batch.getItemsCount(); i++) {
                        ack.addStatuses(Status.FAIL);
                    }
                    sso.onNext(ack.build());
                    return;
                }

                completion.taskStarted();

                try {
                    writeExecutorService.execute(
                            () -> {
                                try {
                                    for (Status status : putDiscoveredItems(batch.getItemsList())) {
                                        ack.addStatuses(status);
                                    }
                                } catch (RuntimeException e) {
                                    LOG.error(
                                            "Caught exception while adding a batch of {} URLs",
                                            batch.getItemsCount(),
                                            e);
                                    ack.clearStatuses();
                                    for (int i = 0; i < batch.getItemsCount(); i++) {
                                        ack.addStatuses(Status.FAIL);
                                    }
                                } finally {
                                    // the ack must go out whatever happened or the stream
                                    // never gets closed and its budget never replenished
                                    try {
                                        sso.onNext(ack.build());
                                    } finally {
                                        completion.taskDone();
                                    }
                                }
                            });
                } catch (RejectedExecutionException e) {
                    // the task never started: tell the client instead of leaving it waiting
                    LOG.error(
                            "Executor rejected putDiscovered batch of {} URLs",
                            batch.getItemsCount(),
                            e);
                    for (int i = 0; i < batch.getItemsCount(); i++) {
                        ack.addStatuses(Status.FAIL);
                    }
                    sso.onNext(ack.build());
                    completion.taskDone();
                }
            }

            @Override
            public void onError(Throwable t) {
                if (t instanceof StatusRuntimeException) {
                    // ignore messages about the client having cancelled
                    if (((StatusRuntimeException) t)
                            .getStatus()
                            .getCode()
                            .equals(io.grpc.Status.Code.CANCELLED)) {
                        return;
                    }
                }
                LOG.error("Error reported {}", t.getMessage());
            }

            @Override
            public void onCompleted() {
                // the response is closed here if all the work for this stream has already
                // ended, or by the last batch to be acked otherwise
                completion.noMoreTasks();
            }
        };
    }

    /**
     * Processes a batch of discovered URLs and returns one status per item, in the order they were
     * given. This default goes through {@link #putURLItem(URLItem)} one URL at a time;
     * implementations can override it to share work across the batch.
     */
    protected Status[] putDiscoveredItems(List<URLInfo> items) {
        final Status[] statuses = new Status[items.size()];
        for (int i = 0; i < items.size(); i++) {
            statuses[i] =
                    putURLItem(
                            URLItem.newBuilder()
                                    .setDiscovered(
                                            DiscoveredURLItem.newBuilder()
                                                    .setInfo(items.get(i))
                                                    .build())
                                    .build());
        }
        return statuses;
    }

    @Override
    public void close() throws IOException {
        closing = true;
        writeExecutorService.shutdown();
        readExecutorService.shutdown();
        try {
            if (!writeExecutorService.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                writeExecutorService.shutdownNow();
            }
            if (!readExecutorService.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                readExecutorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            writeExecutorService.shutdownNow();
            readExecutorService.shutdownNow();
        }
    }

    @Override
    public void setCrawlLimit(CrawlLimitParams params, StreamObserver<Empty> responseObserver) {
        QueueWithinCrawl searchKey = QueueWithinCrawl.get(params.getKey(), params.getCrawlID());

        QueueInterface qi = getQueues().get(searchKey);
        if (qi != null) {
            synchronized (qi) {
                qi.setCrawlLimit(params.getLimit());
            }
        } else {
            LOG.error(
                    "Queue with key: {} and CrawlId: {} was not found.",
                    searchKey.getQueue(),
                    searchKey.getCrawlid());
            responseObserver.onError(
                    new RuntimeException("CrawlId and Queue combination is not found."));
            return;
        }

        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    public abstract void getURLStatus(
            crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest request,
            io.grpc.stub.StreamObserver<URLItem> responseObserver);

    public void listURLs(
            crawlercommons.urlfrontier.Urlfrontier.ListUrlParams request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.URLItem>
                    responseObserver) {

        long maxURLs = request.getSize();
        long start = request.getStart();
        String key = request.getKey();

        String filter = request.getFilter();
        boolean doFilter = StringUtils.isNotBlank(filter); // Should we filter the URLs ?
        boolean ignoreCase = request.getIgnoreCase();

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        // 100 by default
        if (maxURLs == 0) {
            maxURLs = 100;
        }

        LOG.info(
                "Received request to list URLs [size {}; start {}; crawlId {}, key {}]",
                maxURLs,
                start,
                normalisedCrawlID,
                key);

        long pos = -1; // Current position in the list of (filtered) URLs
        long sentCount = 0;

        // a specific queue is targeted: look it up directly instead of scanning the
        // whole map, so that listing a large frontier queue by queue does not cost a
        // full scan per queue
        final Iterator<Entry<QueueWithinCrawl, QueueInterface>> qiterator;
        if (key != null && !key.isEmpty()) {
            final QueueWithinCrawl qwc = QueueWithinCrawl.get(key, normalisedCrawlID);
            final QueueInterface queue = getQueues().get(qwc);
            if (queue == null) {
                responseObserver.onCompleted();
                return;
            }
            qiterator = List.of(Map.entry(qwc, queue)).iterator();
        } else {
            // unordered: the ordered view is rotated by getURLs, which would make a
            // queue show up in two consecutive pages or in none
            qiterator = getQueues().unorderedEntries().iterator();
        }

        while (qiterator.hasNext() && sentCount < maxURLs) {
            Entry<QueueWithinCrawl, QueueInterface> e = qiterator.next();

            // check that it is within the right crawlID
            if (!e.getKey().getCrawlid().equals(normalisedCrawlID)) {
                continue;
            }

            try (CloseableIterator<URLItem> urliter = urlIterator(e)) {
                while (urliter.hasNext() && sentCount < maxURLs) {
                    URLItem cur = urliter.next();

                    if (!doFilter || filterURL(cur, filter, ignoreCase)) {
                        pos++;

                        if (pos >= start && sentCount < maxURLs) {
                            sentCount++;
                            responseObserver.onNext(cur);
                        }
                    }
                }
            } catch (Exception e1) {
                LOG.warn(e1.getMessage(), e1);
            }
        }

        responseObserver.onCompleted();
    }

    protected CloseableIterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry) {
        return urlIterator(qentry, 0L, Long.MAX_VALUE);
    }

    protected abstract CloseableIterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long max);

    /**
     * Builds an URLItem for listURLs (used by fetchURLItems, avoids builder instantiation for every
     * URL)
     *
     * @param builder The URLItem builder
     * @param kbuilder The KnownURLItem builder
     * @param info URLInfo
     * @param refetch refetch date from Epoch in seconds
     * @return
     */
    public static URLItem buildURLItem(
            URLItem.Builder builder,
            KnownURLItem.Builder kbuilder,
            URLInfo info,
            long refetch,
            long creationDate) {
        builder.clear();
        kbuilder.clear();

        kbuilder.setInfo(info);
        kbuilder.setRefetchableFromDate(refetch);
        builder.setKnown(kbuilder.build());
        builder.setCreationDate(creationDate);

        return builder.build();
    }

    /** Count the number of URLs in a given queue/crawl */
    @Override
    public void countURLs(
            CountUrlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver) {

        String key = request.getKey();
        String filter = request.getFilter();
        boolean doFilter = StringUtils.isNotBlank(filter); // Should we filter the URLs ?
        boolean ignoreCase = request.getIgnoreCase();

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        LOG.info(
                "Received request to count URLs [crawlId={}, key={}, filter={}, ignoreCase={}]",
                normalisedCrawlID,
                key,
                filter,
                ignoreCase);

        long totalCount = 0;

        // unordered: nothing here depends on the order and the ordered view is
        // rotated by getURLs, which could yield a queue twice or skip it
        Iterator<Entry<QueueWithinCrawl, QueueInterface>> qiterator =
                getQueues().unorderedEntries().iterator();

        while (qiterator.hasNext()) {
            Entry<QueueWithinCrawl, QueueInterface> e = qiterator.next();

            // check that it is within the right crawlID
            if (!e.getKey().getCrawlid().equals(normalisedCrawlID)) {
                continue;
            }

            // check that it is within the right key/queue
            if (key != null && !key.isEmpty() && !e.getKey().getQueue().equals(key)) {
                continue;
            }

            try (CloseableIterator<URLItem> urliter = urlIterator(e)) {
                while (urliter.hasNext()) {
                    URLItem cur = urliter.next();

                    if (!doFilter || filterURL(cur, filter, ignoreCase)) {
                        totalCount++;
                    }
                }
            } catch (Exception e1) {
                LOG.warn(e1.getMessage(), e1);
            }
        }

        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder()
                        .setValue(totalCount)
                        .build());

        responseObserver.onCompleted();
    }

    /**
     * Check if an URLItem matches a text filter
     *
     * @param cur The URLItem to be filtered
     * @param text The string to search for
     * @param ignoreCase if the filter should be case insensitive
     * @return true if the URLItem matches the filter
     */
    private boolean filterURL(URLItem cur, String text, boolean ignoreCase) {

        String curURL = cur.getKnown().getInfo().getUrl();
        return ignoreCase ? Strings.CI.contains(curURL, text) : Strings.CS.contains(curURL, text);
    }

    @Override
    public void purgeURLs(
            PurgeUrlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver) {

        final String key = request.getKey();
        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());
        int days = request.getDays();

        LOG.info(
                "Received request to purge URLs [crawlId={}, key={}, days={}]",
                normalisedCrawlID,
                key,
                days);

        long deletedCount = 0;

        // Cutoff date  = now - number of days we want to keep
        Instant cutoff = Instant.now().minus(Period.ofDays(days));

        for (Entry<QueueWithinCrawl, QueueInterface> e : getQueues().unorderedEntries()) {

            // check that it is within the right crawlID
            if (!e.getKey().getCrawlid().equals(normalisedCrawlID)) {
                continue;
            }

            // check that it is within the right key/queue
            if (key != null && !key.isEmpty() && !e.getKey().getQueue().equals(key)) {
                continue;
            }

            deletedCount += purgeQueue(e, cutoff);
        }

        responseObserver.onNext(Urlfrontier.Long.newBuilder().setValue(deletedCount).build());
        responseObserver.onCompleted();
    }

    /**
     * Purges the stale URLs of a single queue: scans, collects, then deletes. Backends that need
     * the scan and the deletions to be atomic against their writers (see the memory backend, where
     * URL equality ignores the version) override this and wrap it in the queue's monitor.
     *
     * @return the number of URLs deleted
     */
    protected long purgeQueue(Entry<QueueWithinCrawl, QueueInterface> e, Instant cutoff) {
        long deletedCount = 0;
        try (CloseableIterator<URLItem> urliter = urlIterator(e)) {
            List<URLItem> toDelete = new ArrayList<>();

            while (urliter.hasNext()) {
                URLItem cur = urliter.next();

                if (Instant.ofEpochSecond(cur.getCreationDate()).isBefore(cutoff)) {
                    // Add to deletion list (should not delete while iterating URLItem in
                    // queue)
                    toDelete.add(cur);
                    deletedCount++;
                }
            }

            toDelete.stream().forEach(x -> deleteURLItem(x));

        } catch (Exception e1) {
            LOG.warn(e1.getMessage(), e1);
        }
        return deletedCount;
    }

    /**
     * Deletes a single URLItem
     *
     * @param item
     */
    public abstract void deleteURLItem(URLItem item);
}
