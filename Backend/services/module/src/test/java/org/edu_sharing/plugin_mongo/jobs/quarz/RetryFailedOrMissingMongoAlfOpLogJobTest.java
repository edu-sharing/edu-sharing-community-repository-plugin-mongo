package org.edu_sharing.plugin_mongo.jobs.quarz;

import org.alfresco.repo.security.authentication.AuthenticationUtil;
import org.bson.Document;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLog;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLogRetryHandler;
import org.edu_sharing.plugin_mongo.oplog.person.DeletePersonMongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.io.DeleteIoMongoAlfOpLogData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.convert.MongoConverter;
import org.springframework.data.mongodb.core.query.Query;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RetryFailedOrMissingMongoAlfOpLogJobTest {

    private MongoTemplate mongoTemplate;
    private MongoConverter converter;
    private MongoAlfOpLogRetryHandler<DeletePersonMongoAlfOpLogData> personHandler;
    private RetryFailedOrMissingMongoAlfOpLogJob job;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        mongoTemplate = mock(MongoTemplate.class);
        converter = mock(MongoConverter.class);
        when(mongoTemplate.getConverter()).thenReturn(converter);
        personHandler = mock(MongoAlfOpLogRetryHandler.class);
        when(personHandler.getRetryableType()).thenReturn(DeletePersonMongoAlfOpLogData.class);

        job = new RetryFailedOrMissingMongoAlfOpLogJob();
        set("mongoTemplate", mongoTemplate);
        set("retryHandlers", Collections.singletonList(personHandler));
    }

    private void set(String name, Object value) throws Exception {
        Field f = RetryFailedOrMissingMongoAlfOpLogJob.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(job, value);
    }

    private Document doc(String id) {
        return new Document("_id", id).append("data", new Document("_class", "DeletePersonLoggingAction"));
    }

    private void mapAs(Document raw, MongoAlfOpLogData data) {
        when(converter.read(MongoAlfOpLog.class, raw))
                .thenReturn(new MongoAlfOpLog((String) raw.get("_id"), data, new Date(0)));
    }

    @Test
    void unmappableDocumentIsKeptAndOthersAreProcessed() {
        // Arrange
        Document a = doc("a");
        Document bad = doc("b");
        Document c = doc("c");
        mapAs(a, new DeletePersonMongoAlfOpLogData("n", "u"));
        mapAs(c, new DeletePersonMongoAlfOpLogData("n2", "u2"));
        when(converter.read(MongoAlfOpLog.class, bad)).thenThrow(new RuntimeException("NO_CONSTRUCTOR"));
        when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                .thenReturn(List.of(a, bad, c));

        // Act
        assertDoesNotThrow(() -> job.retryOldEntries());

        // Assert
        verify(personHandler, times(2)).retry(any());
        ArgumentCaptor<Query> removed = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate, times(2)).remove(removed.capture(), eq("mongo_alf_oplog"));
        List<Object> removedIds = new ArrayList<>();
        removed.getAllValues().forEach(q -> removedIds.add(q.getQueryObject().get("_id")));
        assertEquals(List.of("a", "c"), removedIds);
    }

    @Test
    void missingHandlerAndFailingHandlerLeaveDocumentInPlace() {
        // Arrange
        Document noHandler = doc("x");
        Document failing = doc("y");
        mapAs(noHandler, new DeleteIoMongoAlfOpLogData());
        mapAs(failing, new DeletePersonMongoAlfOpLogData("n", "u"));
        Mockito.doThrow(new IllegalStateException("boom")).when(personHandler).retry(any());
        when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                .thenReturn(List.of(noHandler, failing));

        // Act
        assertDoesNotThrow(() -> job.retryOldEntries());

        // Assert
        verify(mongoTemplate, never()).remove(any(Query.class), eq("mongo_alf_oplog"));
    }

    @Test
    void pagesThroughMultipleBatchesWithIdCursor() {
        // Arrange
        List<Document> first = new ArrayList<>();
        for (int i = 0; i < RetryFailedOrMissingMongoAlfOpLogJob.BATCH_SIZE; i++) {
            Document d = doc(String.format("%05d", i));
            mapAs(d, new DeletePersonMongoAlfOpLogData("n", "u"));
            first.add(d);
        }
        Document last = doc("99999");
        mapAs(last, new DeletePersonMongoAlfOpLogData("n", "u"));
        when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                .thenReturn(first, List.of(last));

        job.maxPerRun = 0;

        // Act
        job.retryOldEntries();

        // Assert
        ArgumentCaptor<Query> queries = ArgumentCaptor.forClass(Query.class);
        verify(mongoTemplate, times(2)).find(queries.capture(), eq(Document.class), eq("mongo_alf_oplog"));
        assertEquals(false, queries.getAllValues().get(0).getQueryObject().containsKey("_id"));
        Document idCondition = (Document) queries.getAllValues().get(1).getQueryObject().get("_id");
        assertEquals("00999", idCondition.get("$gt"));
        verify(personHandler, times(RetryFailedOrMissingMongoAlfOpLogJob.BATCH_SIZE + 1)).retry(any());
        verify(mongoTemplate, times(RetryFailedOrMissingMongoAlfOpLogJob.BATCH_SIZE + 1))
                .remove(any(Query.class), eq("mongo_alf_oplog"));
    }

    private List<Document> validDocs(int count) {
        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Document d = doc("id" + i);
            mapAs(d, new DeletePersonMongoAlfOpLogData("n", "u"));
            docs.add(d);
        }
        return docs;
    }

    @Test
    void maxPerRunLimitsRetryAttempts() {
        // Arrange
        job.maxPerRun = 2;
        List<Document> docs = validDocs(5);
        when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                .thenReturn(docs);

        // Act
        job.retryOldEntries();

        // Assert
        verify(personHandler, times(2)).retry(any());
        verify(mongoTemplate, times(2)).remove(any(Query.class), eq("mongo_alf_oplog"));
        verify(mongoTemplate, times(1)).find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog"));
    }

    @Test
    void maxPerRunZeroOrNegativeMeansUnlimited() {
        for (int limit : new int[]{0, -1}) {
            // Arrange
            Mockito.clearInvocations(personHandler, mongoTemplate);
            job.maxPerRun = limit;
            List<Document> docs = validDocs(5);
            when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                    .thenReturn(docs);

            // Act
            job.retryOldEntries();

            // Assert
            verify(personHandler, times(5)).retry(any());
            verify(mongoTemplate, times(5)).remove(any(Query.class), eq("mongo_alf_oplog"));
        }
    }

    @Test
    void unmappableAndHandlerlessDocumentsDoNotCountAgainstLimit() {
        // Arrange
        job.maxPerRun = 2;
        Document bad = doc("bad");
        when(converter.read(MongoAlfOpLog.class, bad)).thenThrow(new RuntimeException("NO_CONSTRUCTOR"));
        Document noHandler = doc("nh");
        mapAs(noHandler, new DeleteIoMongoAlfOpLogData());
        List<Document> docs = new ArrayList<>(List.of(bad, noHandler));
        docs.addAll(validDocs(3));
        when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                .thenReturn(docs);

        // Act
        job.retryOldEntries();

        // Assert
        verify(personHandler, times(2)).retry(any());
        verify(mongoTemplate, times(2)).remove(any(Query.class), eq("mongo_alf_oplog"));
    }

    @Test
    void executeInternalRunsRetriesAsSystemUser() {
        // Arrange
        Document a = doc("a");
        mapAs(a, new DeletePersonMongoAlfOpLogData("n", "u"));
        when(mongoTemplate.find(any(Query.class), eq(Document.class), eq("mongo_alf_oplog")))
                .thenReturn(List.of(a));
        AtomicReference<String> runAsUser = new AtomicReference<>();
        doAnswer(invocation -> {
            runAsUser.set(AuthenticationUtil.getRunAsUser());
            return null;
        }).when(personHandler).retry(any());

        // Act
        job.executeInternal(null);

        // Assert
        verify(personHandler, times(1)).retry(any());
        assertEquals(AuthenticationUtil.getSystemUserName(), runAsUser.get());
    }
}
