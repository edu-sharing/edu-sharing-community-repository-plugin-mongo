package org.edu_sharing.plugin_mongo.oplog.authority;

import org.alfresco.repo.policy.PolicyComponent;
import org.alfresco.service.cmr.repository.NodeRef;
import org.alfresco.service.cmr.repository.NodeService;
import org.alfresco.service.cmr.repository.StoreRef;
import org.edu_sharing.plugin_mongo.oplog.MongoAlfOpLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MongodbAuthorityDeleteOpLogProducerTest {

    private static final String NODE_ID = "0a1b2c3d-1111-2222-3333-444455556666";
    private static final NodeRef WORKSPACE_REF = new NodeRef(StoreRef.STORE_REF_WORKSPACE_SPACESSTORE, NODE_ID);

    private NodeService nodeService;
    private MongodbAuthorityDeletedAware deletedAware;
    private MongodbAuthorityDeleteOpLogProducer producer;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        nodeService = mock(NodeService.class);
        deletedAware = mock(MongodbAuthorityDeletedAware.class);
        ObjectProvider<MongodbAuthorityDeletedAware> provider = mock(ObjectProvider.class);
        when(provider.orderedStream()).thenAnswer(i -> Stream.of(deletedAware));
        producer = new MongodbAuthorityDeleteOpLogProducer(provider, mock(PolicyComponent.class), nodeService, mock(MongoAlfOpLogService.class));
    }

    @Test
    void retryWithBareUuidChecksWorkspaceNodeAndCallsDeletedAwareWhenNodeIsGone() {
        // Arrange
        DeleteAuthorityMongoAlfOpLogData data = new DeleteAuthorityMongoAlfOpLogData(null, NODE_ID, new java.util.Date());
        when(nodeService.exists(WORKSPACE_REF)).thenReturn(false);

        // Act
        assertDoesNotThrow(() -> producer.retry(data));

        // Assert
        verify(nodeService).exists(WORKSPACE_REF);
        verify(deletedAware).onAuthorityDeleted(data);
    }

    @Test
    void retryWithBareUuidDoesNotCallDeletedAwareWhenNodeStillExists() {
        // Arrange
        DeleteAuthorityMongoAlfOpLogData data = new DeleteAuthorityMongoAlfOpLogData(null, NODE_ID, new java.util.Date());
        when(nodeService.exists(WORKSPACE_REF)).thenReturn(true);

        // Act
        assertDoesNotThrow(() -> producer.retry(data));

        // Assert
        verify(nodeService).exists(WORKSPACE_REF);
        verify(deletedAware, never()).onAuthorityDeleted(data);
    }
}
