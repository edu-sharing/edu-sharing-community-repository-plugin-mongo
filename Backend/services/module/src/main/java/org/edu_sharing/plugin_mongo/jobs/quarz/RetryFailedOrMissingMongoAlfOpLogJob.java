package org.edu_sharing.plugin_mongo.jobs.quarz;


import lombok.extern.slf4j.Slf4j;
import org.alfresco.repo.security.authentication.AuthenticationUtil;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLog;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLogRetryHandler;
import org.edu_sharing.repository.server.jobs.quartz.AbstractJobMapAnnotationParams;
import org.edu_sharing.repository.server.jobs.quartz.annotation.JobDescription;
import org.edu_sharing.repository.server.jobs.quartz.annotation.JobFieldDescription;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A job for retrying operations on failed or missing MongoDB Alfresco operation logs.
 * <p>
 * This job processes entries from the MongoDB Alfresco operation logs that have
 * timestamps before a specified offset relative to the current time. Each entry is
 * retried using the appropriate retry handler. Successfully retried entries are
 * removed from the database; failed retries are logged for further investigation.
 * <p>
 * The class extends {@link AbstractJobMapAnnotationParams}, providing logic for
 * parameterized execution using job data maps.
 * <p>
 * Required components, such as a repository to access logs and a list of retry
 * handlers, are injected via Spring's dependency injection.
 *
 * Responsibilities:
 * - Retrieve operation logs older than the specified time offset from the current time.
 * - Match the operation log to the appropriate retry handler based on the log data type.
 * - Process each operation log by attempting retry using the appropriate handler.
 * - Log success or failure of retry operations.
 * - Remove successfully processed logs from the database.
 */
@Slf4j
@JobDescription(
        description = "This job processes entries from the MongoDB Alfresco operation logs that have " +
                "timestamps before a specified offset relative to the current time. Each entry is " +
                "retried using the appropriate retry handler. Successfully retried entries are " +
                "removed from the database; failed retries are logged for further investigation."
)
@SuppressWarnings("SpringJavaInjectionPointsAutowiringInspection")
public class RetryFailedOrMissingMongoAlfOpLogJob extends AbstractJobMapAnnotationParams {

    static final String COLLECTION = "mongo_alf_oplog";
    static final int BATCH_SIZE = 1000;

    @Autowired
    private MongoTemplate mongoTemplate;

    @Autowired
    private List<MongoAlfOpLogRetryHandler<?>> retryHandlers;

    @JobFieldDescription(
            description = "We need to set an min time offset in milliseconds, so that no running transactions are effected. The default is 6h",
            sampleValue = "216000000")
    protected int minTimeOffset = 6*60*60*1000;

    @JobFieldDescription(
            description = "Maximum number of retry attempts (handler invocations, successful or failed) per run. " +
                    "The remaining entries are processed in the next run. A value <= 0 means unlimited. The default is 1000",
            sampleValue = "1000")
    protected int maxPerRun = 1000;

    /**
     * The Quartz worker thread has no Alfresco authentication, but the retry handlers call secured
     * Alfresco services (e.g. {@code NodeService.exists}), which fail without a SecureContext.
     * Therefore the retries run as the system user.
     */
    @Override
    protected void executeInternal(JobExecutionContext jobExecutionContext) {
        AuthenticationUtil.runAsSystem(() -> {
            retryOldEntries();
            return null;
        });
    }

    /**
     * Reads the oplog collection in batches as raw documents (cursor on {@code _id}), so that a single
     * document which cannot be mapped does not abort the whole run. Unmappable documents and documents
     * without a retry handler are logged and left in the collection; they do not count against
     * {@link #maxPerRun}, as they do not invoke a handler.
     * <p>
     * At most {@link #maxPerRun} retry attempts are made per run (<= 0 means unlimited), to throttle the load
     * caused by the handlers (e.g. an Elasticsearch delete_by_query per entry). Known risk: entries at the
     * beginning (ordered by {@code _id}) that fail permanently consume budget in every run and can starve
     * the entries behind them.
     */
    void retryOldEntries() {
        int succeeded = 0;
        int failed = 0;
        int unmappable = 0;
        int total = 0;
        int attempts = 0;
        boolean limited = maxPerRun > 0;
        boolean limitReached = false;

        Map<Class<?>, MongoAlfOpLogRetryHandler<?>> mappedRetryHandlers = retryHandlers.stream()
                .collect(Collectors.toMap(MongoAlfOpLogRetryHandler::getRetryableType, x -> x));

        Date cutoff = new Date(System.currentTimeMillis() - minTimeOffset);
        Object lastId = null;
        batches:
        while (true) {
            if (limited && attempts >= maxPerRun) {
                // never query with limit 0, which MongoDB treats as "no limit"
                limitReached = true;
                break;
            }
            int batchLimit = limited ? Math.min(BATCH_SIZE, maxPerRun - attempts) : BATCH_SIZE;
            Criteria criteria = Criteria.where("timestamp").lt(cutoff);
            if (lastId != null) {
                criteria = criteria.and("_id").gt(lastId);
            }
            Query query = new Query(criteria).with(Sort.by(Sort.Direction.ASC, "_id")).limit(batchLimit);
            List<org.bson.Document> batch = mongoTemplate.find(query, org.bson.Document.class, COLLECTION);
            if (batch.isEmpty()) {
                break;
            }

            for (org.bson.Document raw : batch) {
                if (limited && attempts >= maxPerRun) {
                    limitReached = true;
                    break batches;
                }
                total++;
                lastId = raw.get("_id");
                MongoAlfOpLog oplog;
                try {
                    oplog = mongoTemplate.getConverter().read(MongoAlfOpLog.class, raw);
                } catch (Exception e) {
                    unmappable++;
                    Object dataClass = raw.get("data") instanceof org.bson.Document
                            ? ((org.bson.Document) raw.get("data")).get("_class") : null;
                    log.error("Cannot map oplog {} (data._class={}), leaving it in place: {}",
                            lastId, dataClass, e.getMessage(), e);
                    continue;
                }
                try {
                    MongoAlfOpLogData data = oplog.getData();
                    MongoAlfOpLogRetryHandler<?> handler = data == null ? null : mappedRetryHandlers.get(data.getClass());
                    if (handler == null) {
                        failed++;
                        log.error("No retry handler for oplog {} with data type {}, leaving it in place",
                                oplog.getId(), data == null ? null : data.getClass().getName());
                        continue;
                    }
                    log.info("Retrying oplog {} with data {}", oplog.getId(), data);
                    attempts++;
                    handler.retry(data);
                    mongoTemplate.remove(new Query(Criteria.where("_id").is(lastId)), COLLECTION);
                    succeeded++;
                } catch (Exception e) {
                    log.error("Error on retrying oplog {}: {}", oplog.getId(), e.getMessage(), e);
                    failed++;
                }
            }

            if (batch.size() < batchLimit) {
                break;
            }
        }
        if (limitReached) {
            log.info("Reached the limit of {} retry attempts per run, the remaining oplogs are processed in the next run", maxPerRun);
        }
        log.info("Finished retrying {} oplogs, with {} succeeded, {} failed and {} unmappable",
                total, succeeded, failed, unmappable);
    }
}
