package org.edu_sharing.plugin_mongo.mongo;

import org.bson.Document;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLog;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.authority.DeleteAuthorityMongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.io.DeleteIoMongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.map.DeleteMapMongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.person.DeletePersonMongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.user_activity.UserNodeActivityData;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.NoOpDbRefResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;

import java.util.Collections;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoDbConfigurationTest {

    @Test
    void initialEntitySetContainsAllOpLogDataTypes() throws Exception {
        // Arrange
        MongoDbConfiguration configuration = new MongoDbConfiguration(
                Mockito.mock(MongoSettings.class), null, null, null, null);

        // Act
        Set<Class<?>> entities = configuration.getInitialEntitySet();

        // Assert
        assertTrue(entities.contains(DeletePersonMongoAlfOpLogData.class));
        assertTrue(entities.contains(DeleteAuthorityMongoAlfOpLogData.class));
        assertTrue(entities.contains(DeleteIoMongoAlfOpLogData.class));
        assertTrue(entities.contains(DeleteMapMongoAlfOpLogData.class));
        assertTrue(entities.contains(UserNodeActivityData.class));
        assertFalse(entities.contains(MongoAlfOpLogData.class));
    }

    @Test
    void typeAliasIsResolvableAfterRestartOnlyWithRegisteredEntities() throws Exception {
        // Arrange
        Document raw = new Document("_id", "1")
                .append("data", new Document("_class", "DeletePersonLoggingAction")
                        .append("nodeId", "n1").append("username", "u1"));

        MongoMappingContext withoutFix = new MongoMappingContext();
        withoutFix.setInitialEntitySet(Collections.singleton(MongoAlfOpLog.class));
        withoutFix.afterPropertiesSet();

        MongoMappingContext withFix = new MongoMappingContext();
        withFix.setInitialEntitySet(MongoDbConfiguration.scanOpLogDataTypes());
        withFix.getPersistentEntity(MongoAlfOpLog.class);
        withFix.afterPropertiesSet();

        // Act
        Exception failure = null;
        try {
            converter(withoutFix).read(MongoAlfOpLog.class, raw);
        } catch (Exception e) {
            failure = e;
        }
        MongoAlfOpLog read = converter(withFix).read(MongoAlfOpLog.class, raw);

        // Assert
        assertTrue(failure != null && String.valueOf(failure.getMessage()).contains("NO_CONSTRUCTOR"),
                "expected NO_CONSTRUCTOR without registered entities, got: " + failure);
        DeletePersonMongoAlfOpLogData data = assertInstanceOf(DeletePersonMongoAlfOpLogData.class, read.getData());
        assertEquals("n1", data.getNodeId());
        assertEquals("u1", data.getUsername());
    }

    private static MappingMongoConverter converter(MongoMappingContext context) {
        MappingMongoConverter converter = new MappingMongoConverter(NoOpDbRefResolver.INSTANCE, context);
        converter.afterPropertiesSet();
        return converter;
    }
}
