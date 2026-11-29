package com.example.screenerapi.service;

import com.example.screenerapi.entity.StockInfo;
import com.example.screenerapi.entity.StockPrice5Min;
import com.example.screenerapi.repository.StockPrice5MinRepository;
import com.example.screenerapi.service.AdxService.AdxResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class PriorityStockProcessor implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(PriorityStockProcessor.class);

    private final ScanxClient scanxClient;
    private final StockService stockService;
    private final StockInfoService stockInfoService;
    private final StockPrice5MinRepository stockPriceRepository;
    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(3);
    private final ReentrantLock processingGate = new ReentrantLock(true);
    private final ReentrantLock coordinationLock = new ReentrantLock(true);
    private final Condition priorityFinished = coordinationLock.newCondition();

    @Value("${stock.processor.enabled:false}")
    private boolean enabled;
    @Value("${external.api.url}")
    private String externalApiUrl;
    @Value("${scanx.api.url:https://scanx-analytics.dhan.co/customscan/v2/fetchdt}")
    private String scanxUrl;
    
    @Value("${adx.uptrend5Min.request.body:}") //this is for old URL( need to use old payload structure)
    private String uptrendRequest;

    @Value("${adx.downtrend5Min.request.body:}")//this is for old URL( need to use old payload structure)
    private String downtrendRequest;

    @Value("${scanx.uptrend.request.body:}") //this is for new URL( need to use new payload structure)
    private String uptrendRequest_new;

    @Value("${scanx.downtrend.request.body:}") //this is for new URL( need to use new payload structure)
    private String downtrendRequest_new;

    @Value("${scanx.use.url:}")
    private String useOldOrNewUrl ;

    @Value("${scanx.unusual-volume.request.body:}")
    private String unusualVolumeRequest_new;

    @Value("${adx.highvolume.request.body:}")
    private String unusualVolumeRequest ;

    @Value("${adx.highvolume.request.bodyPg2:}")
    private String unusualVolumeRequestPg2 ;

    @Value("${stock.processor.interval.minutes:5}")
    private long intervalMinutes;
    @Value("${stock.processor.low-priority.interval.minutes:1}")
    private long lowPriorityIntervalMinutes;
    @Value("${stock.processor.low-priority.mode:repeat}")
    private String lowPriorityMode;
    @Value("${nse_index:}")
    private String nseIndices;
    @Value("${bse_index:}")
    private String bseIndices;

    private volatile boolean running;
    private volatile boolean highPriorityRunning;
    private volatile boolean lowPriorityRunning;
    private ScheduledFuture<?> highPriorityTask;
    private ScheduledFuture<?> lowPriorityTask;
    private ScheduledFuture<?> adxTask;
    private final Map<String, ScanxStock> stocksPendingAdx = new ConcurrentHashMap<>();

    public PriorityStockProcessor(ScanxClient scanxClient, StockService stockService,
                                  StockInfoService stockInfoService,
                                  StockPrice5MinRepository stockPriceRepository) {
        this.scanxClient = scanxClient;
        this.stockService = stockService;
        this.stockInfoService = stockInfoService;
        this.stockPriceRepository = stockPriceRepository;
    }

    @Override
    public void start() {
        if (!enabled || running) {
            return;
        }
        running = true;
        long initialDelay = initialDelaySeconds();
        highPriorityTask = executor.scheduleAtFixedRate(this::runHighPriority, initialDelay,
                Math.max(1, intervalMinutes) * 60, TimeUnit.SECONDS);
        if ("one-pass".equalsIgnoreCase(lowPriorityMode)) {
            lowPriorityTask = executor.schedule(this::runLowPriority, initialDelay +2, TimeUnit.SECONDS);
        } else {
            lowPriorityTask = executor.scheduleAtFixedRate(this::runLowPriority, initialDelay +2,
                    Math.max(1, lowPriorityIntervalMinutes) * 60, TimeUnit.SECONDS);
        }
        adxTask = executor.scheduleAtFixedRate(this::runAdx, initialDelay + 5,
            Math.max(1, intervalMinutes/3) * 60, TimeUnit.SECONDS);
        log.info("Processor scheduler enabled; first cycle in {} seconds", initialDelay);
    }

    long initialDelaySeconds() {
        Instant now = Instant.now();
        long epochMinutes = now.getEpochSecond() / 60;
        long nextBoundary = ((epochMinutes / 5) + 1) * 5;
        double boundarytime = (nextBoundary +0.4) * 60;
        
        double currTime = now.getEpochSecond();
        log.info("calculating init delay : minutes:{}; seconds:{}; {}", nextBoundary, 
            boundarytime, currTime);
        return Math.max(0, ( (nextBoundary * 60)+ 3 ) - now.getEpochSecond() );
    }

    private void runHighPriority() {
        log.info("started high priority processing");
        coordinationLock.lock();
        try {
            if (!running || highPriorityRunning) {
                return;
            }
            highPriorityRunning = true;
            priorityFinished.signalAll();
        } finally {
            coordinationLock.unlock();
        }

        processingGate.lock();
        long started = System.currentTimeMillis();
        log.info("------------------------------------");
        log.info("HIGH Priority cycle started");
        Map<String, ScanxStock> stocks = new LinkedHashMap<>();
        try {
            try {
                if (useOldOrNewUrl.equalsIgnoreCase("old")){
                    addStocks(stocks, scanxClient.fetch(scanxUrl, uptrendRequest));
                    addStocks(stocks, scanxClient.fetch(scanxUrl, downtrendRequest));
                }else {
                    addStocks(stocks, scanxClient.fetch(scanxUrl, uptrendRequest_new));
                    addStocks(stocks, scanxClient.fetch(scanxUrl, downtrendRequest_new));
                }
            } catch (Exception fetchException) {
                log.warn("Fetch failed during HIGH priority cycle, skipping remaining fetch calls and proceeding to addIndices", fetchException);
            }
            addIndices(stocks);
            ProcessingCounts counts = processHighPriorityStocks(stocks.values());
            log.info("HIGH Priority cycle finished: candidates={}, processed={}, failed={}, durationMs={}",
                    stocks.size(), counts.processed, counts.failed, System.currentTimeMillis() - started);
            log.info("++++++++++++++++++++++++++++ HIGH priority cycle finished");
        } catch (Exception exception) {
            log.error("HIGH Priority cycle failed", exception);
        } finally {
            stocks.clear();
            processingGate.unlock();
            coordinationLock.lock();
            try {
                highPriorityRunning = false;
                priorityFinished.signalAll();
            } finally {
                coordinationLock.unlock();
            }
        }
    }

    private ProcessingCounts processHighPriorityStocks(Iterable<ScanxStock> stocks) {
        ProcessingCounts counts = new ProcessingCounts();
        for (ScanxStock stock : stocks) {
            try {
                processStock(stock, "HIGH Priority");
                stocksPendingAdx.put(stock.getIsin(), stock);
                counts.processed++;
            } catch (Exception exception) {
                counts.failed++;
                log.error("HIGH Priority failed for ISIN={}", stock.getIsin(), exception);
            }
        }
        return counts;
    }

    private void runLowPriority() {
        log.info("processing low priority");
        if (!awaitPriorityFinished()) {
            log.info("high priority thread is running, so postpone low priority processing.");
            return;
        }
        /*coordinationLock.lock();
        try {
            if (!running || highPriorityRunning) {
                return;
            }
            lowPriorityRunning = true;
        } finally {
            coordinationLock.unlock();
        }*/
        /*long started = System.currentTimeMillis();
        log.info("LOW Priority cycle started");
        ProcessingCounts counts = new ProcessingCounts();*/
        try {
            /*List<ScanxStock> stocks = scanxClient.fetch(scanxUrl, unusualVolumeRequest);
            for (ScanxStock stock : stocks) {
                if (!awaitPriorityFinished()) {
                    log.info("LOW Priority paused before next stock");
                    break;
                }
                processingGate.lock();
                try {
                    if (!isPriorityIdle()) {
                        log.info("LOW Priority paused before processing ISIN={}", stock.getIsin());
                        break;
                    }
                    StockInfo info = stockInfoService.findByIsin(stock.getIsin());
                    if (recentlyProcessed(info)) {
                        counts.skipped++;
                        log.info("LOW Priority skipped recently processed ISIN={}", stock.getIsin() + ";" 
                            + stock.getDisplayName());
                        continue;
                    }
                    try {
                        processStock(stock, "LOW Priority");
                        stocksPendingAdx.put(stock.getIsin(), stock);
                        counts.processed++;
                    } catch (Exception exception) {
                        counts.failed++;
                        log.error("LOW Priority failed for ISIN={}", stock.getIsin(), exception);
                    }
                } finally {
                    processingGate.unlock();
                }
            }
            log.info("LOW Priority cycle finished: candidates={}, processed={}, skipped={}, failed={}, durationMs={}",
                    stocks.size(), counts.processed, counts.skipped, counts.failed,
                    System.currentTimeMillis() - started);*/
            log.info("LOW Priority cycle started");
            processLowPriorityStocks(unusualVolumeRequest);
            processLowPriorityStocks(unusualVolumeRequestPg2);
        } catch (Exception exception) {
            log.error("LOW Priority cycle failed", exception);
        } finally {
            /*coordinationLock.lock();
            try {
                lowPriorityRunning = false;
                priorityFinished.signalAll();
            } finally {
                coordinationLock.unlock();
            }*/
        }
    }

    private void processLowPriorityStocks(String requestBody){
        long started = System.currentTimeMillis();
        ProcessingCounts counts = new ProcessingCounts();
        List<ScanxStock> stocks = scanxClient.fetch(scanxUrl, requestBody);
        for (ScanxStock stock : stocks) {
            if (!awaitPriorityFinished()) {
                log.info("LOW Priority paused before next stock");
                break;
            }
            processingGate.lock();
            try {
                if (!isPriorityIdle()) {
                    log.info("LOW Priority paused before processing ISIN={}", stock.getIsin());
                    break;
                }
                StockInfo info = stockInfoService.findByIsin(stock.getIsin());
                if (recentlyProcessed(info)) {
                    counts.skipped++;
                    log.info("LOW Priority skipped recently processed ISIN={}", stock.getIsin() + ";" 
                        + stock.getDisplayName());
                    continue;
                }
                try {
                    processStock(stock, "LOW Priority");
                    stocksPendingAdx.put(stock.getIsin(), stock);
                    counts.processed++;
                } catch (Exception exception) {
                    counts.failed++;
                    log.error("LOW Priority failed for ISIN={}", stock.getIsin(), exception);
                }
            } finally {
                processingGate.unlock();
            }
        }
        log.info("LOW Priority cycle finished: candidates={}, processed={}, skipped={}, failed={}, durationMs={}",
                stocks.size(), counts.processed, counts.skipped, counts.failed,
                System.currentTimeMillis() - started);
    }

    private void runAdx() {
        log.info("running adx processing");
        /* if (!awaitAllPriorityFinished()) {
            log.info("adx processing return since some other priority thread running.");
            return;
        }

        processingGate.lock(); */
        try {
            /* if (!isPriorityIdle()) {
                return;
            } */
            Map<String, ScanxStock> stocksToProcess = new LinkedHashMap<>(stocksPendingAdx);
            stocksPendingAdx.keySet().removeAll(stocksToProcess.keySet());
            for (ScanxStock stock : stocksToProcess.values()) {
                try {
                    persistMissingAdxValues(stock.getIsin());
                } catch (Exception exception) {
                    log.error("ADX processing failed for ISIN={}", stock.getIsin(), exception);
                }
            }
            stocksToProcess.clear();
            stocksToProcess = null;
        } finally {
            //processingGate.unlock();
        }
    }

    private boolean awaitAllPriorityFinished() {
        coordinationLock.lock();
        try {
            while (running && (highPriorityRunning || lowPriorityRunning)) {
                log.info("ADX processing paused while priority processing is running");
                try {
                    priorityFinished.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return running;
        } finally {
            coordinationLock.unlock();
        }
    }

    private void persistMissingAdxValues(String isin) {
        if (stockPriceRepository.countCandlesWithMissingAdxValues(isin) == 0) {
            log.debug("Skipping ADX calculation for ISIN={} because all candles are complete", isin);
            return;
        }

        List<AdxResult> adxResults = stockService.getAdxValues(isin, System.currentTimeMillis(), 120, 14);
        if (adxResults == null || adxResults.isEmpty()) {
            return;
        }

        Map<Long, AdxResult> resultsByTime = new HashMap<>();
        List<Long> times = new ArrayList<>(adxResults.size());
        for (AdxResult result : adxResults) {
            resultsByTime.put(result.timeInMillis, result);
            times.add(result.timeInMillis);
        }

        List<StockPrice5Min> candles = stockPriceRepository.findByIsinAndTimeInMillisIn(isin, times);
        List<StockPrice5Min> changed = new ArrayList<>();
        for (StockPrice5Min candle : candles) {
            AdxResult result = resultsByTime.get(candle.getTimeInMillis());
            if (result == null) {
                continue;
            }
            boolean updated = false;
            if (candle.getAdxValue() == null) {
                candle.setAdxValue(result.adx);
                updated = true;
            }
            if (candle.getPlusDIValue() == null) {
                candle.setPlusDIValue(result.plusDI);
                updated = true;
            }
            if (candle.getMinusDIValue() == null) {
                candle.setMinusDIValue(result.minusDI);
                updated = true;
            }
            if (updated) {
                changed.add(candle);
            }
        }
        if (!changed.isEmpty()) {
            stockPriceRepository.saveAll(changed);
        }
        calculateAndPersistAverageVolume(isin);
        candles.clear();
        times.clear();
    }

    private void calculateAndPersistAverageVolume(String isin) {
        List<StockPrice5Min> candles = stockPriceRepository.findRecentCandles(
                isin, System.currentTimeMillis(), 120);
        if (candles.isEmpty()) {
            return;
        }

        Collections.reverse(candles);
        long volumeSum = 0;
        int validVolumeCount = 0;

        for (int index = 0; index < candles.size(); index++) {
            StockPrice5Min candle = candles.get(index);
            Long volume = candle.getVolume();
            if (volume != null) {
                volumeSum += volume;
                validVolumeCount++;
            }

            int windowStart = Math.max(0, index - 14);
            if (windowStart > 0) {
                Long expiredVolume = candles.get(windowStart - 1).getVolume();
                if (expiredVolume != null) {
                    volumeSum -= expiredVolume;
                    validVolumeCount--;
                }
            }

            candle.setAverageVolume(validVolumeCount == 0
                    ? null
                    : Math.round((double) volumeSum / validVolumeCount));
        }

        stockPriceRepository.saveAll(candles);
    }

    private boolean awaitPriorityFinished() {
        coordinationLock.lock();
        try {
            while (running && highPriorityRunning) {
                log.info("LOW Priority paused while HIGH Priority is running");
                try {
                    priorityFinished.await();
                } catch (InterruptedException exception) {
                    log.info("exception when calling await() in LowPriority; ",exception.getMessage());
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return running;
        } finally {
            log.info("in awaitPriorityFinished before unlocking coordinationLock");
            coordinationLock.unlock();
        }
    }

    private boolean isPriorityIdle() {
        coordinationLock.lock();
        try {
            return running && !highPriorityRunning;
        } finally {
            coordinationLock.unlock();
        }
    }

    private boolean recentlyProcessed(StockInfo info) {
        if (info == null || info.getTimeAtLastDataFetch() == null) {
            return false;
        }
        try {
            long lastFetch = Long.parseLong(info.getTimeAtLastDataFetch());
            return lastFetch >= System.currentTimeMillis() - Math.max(1, lowPriorityIntervalMinutes) * 60_000;
        } catch (NumberFormatException exception) {
            log.warn("Ignoring invalid last fetch time for ISIN {}", info.getIsin());
            return false;
        }
    }

    private void processStock(ScanxStock stock, String priority) {
        long started = System.currentTimeMillis();
        if (stock.getIsin() == null || stock.getIsin().isBlank()) {
            throw new IllegalArgumentException("Stock identity is required");
        }
        Long fetchTime = System.currentTimeMillis();
        stockService.subsequentFetchAndStoreCandles(stock.getDisplayName(), stock.getIsin(), "5",
                fetchTime, externalApiUrl);
        String name = stock.getDisplayName() == null ? stock.getSymbol() : stock.getDisplayName();
        stockInfoService.updateLastDataFetch(stock.getIsin(), name, fetchTime);
        log.info("{} processed ISIN={} durationMs={}", priority, stock.getIsin() + ";" +
                stock.getDisplayName(),
                System.currentTimeMillis() - started);
    }

    private void addStocks(Map<String, ScanxStock> target, List<ScanxStock> stocks) {
        if (stocks == null) {
            return;
        }
        for (ScanxStock stock : stocks) {
            if (stock != null && stock.getIsin() != null && !stock.getIsin().isBlank()) {
                target.putIfAbsent(stock.getIsin(), stock);
            }
        }
    }

    private void addIndices(Map<String, ScanxStock> target) {
        addIndexValues(target, nseIndices);
        addIndexValues(target, bseIndices);
    }

    private void addIndexValues(Map<String, ScanxStock> target, String values) {
        if (values == null || values.isBlank()) {
            return;
        }
        for (String value : values.split(",")) {
            String index = value.trim();
            if (!index.isEmpty()) {
                target.putIfAbsent(index, new ScanxStock(index, index, index, java.util.Collections.emptyMap()));
            }
        }
    }

    private static class ProcessingCounts {
        private int processed;
        private int skipped;
        private int failed;
    }

    @Override
    public void stop() {
        coordinationLock.lock();
        try {
            running = false;
            priorityFinished.signalAll();
        } finally {
            coordinationLock.unlock();
        }
        if (highPriorityTask != null) {
            highPriorityTask.cancel(false);
        }
        if (lowPriorityTask != null) {
            lowPriorityTask.cancel(false);
        }
        if (adxTask != null) {
            adxTask.cancel(false);
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("Processor executor did not terminate within shutdown timeout");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt() ;
            log.warn("Interrupted while stopping processor executor");
        }
    }

    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
    @Override public boolean isAutoStartup() { return true; }
}