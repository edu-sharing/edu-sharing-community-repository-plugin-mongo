package org.edu_sharing.plugin_mongo.suggestion;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.alfresco.repo.dictionary.DictionaryComponent;
import org.alfresco.repo.security.authentication.AuthenticationUtil;
import org.alfresco.service.cmr.dictionary.DataTypeDefinition;
import org.alfresco.service.cmr.dictionary.PropertyDefinition;
import org.alfresco.service.namespace.QName;
import org.edu_sharing.plugin_mongo.oplog.io.DeleteIoMongoAlfOpLogData;
import org.edu_sharing.plugin_mongo.oplog.io.MongodbIoDeletedAware;
import org.edu_sharing.repository.client.tools.CCConstants;
import org.edu_sharing.restservices.suggestions.v1.dto.CreateSuggestionRequestDTO;
import org.edu_sharing.service.nodeservice.NodeService;
import org.edu_sharing.service.permission.annotation.NodePermission;
import org.edu_sharing.service.permission.annotation.Permission;
import org.edu_sharing.service.suggestion.PropertySuggestion;
import org.edu_sharing.service.suggestion.SuggestionService;
import org.edu_sharing.service.suggestion.SuggestionStatus;
import org.edu_sharing.service.suggestion.SuggestionType;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@RequiredArgsConstructor
public class MongoSuggestionService implements SuggestionService, MongodbIoDeletedAware {

    private final SuggestionRepository repository;
    private final DictionaryComponent dictionaryComponent;
    private final NodeService nodeService;

    private final Map<QName, Class<?>> typeMapping = new HashMap<>() {{
        put(DataTypeDefinition.TEXT, String.class);
        put(DataTypeDefinition.MLTEXT, String.class);
        put(DataTypeDefinition.NODE_REF, String.class);
        put(DataTypeDefinition.DATE, Long.class);
        put(DataTypeDefinition.DATETIME, Long.class);
        put(DataTypeDefinition.INT, Long.class);
        put(DataTypeDefinition.LONG, Long.class);
        put(DataTypeDefinition.FLOAT, Double.class);
        put(DataTypeDefinition.DOUBLE, Double.class);
        put(DataTypeDefinition.BOOLEAN, Boolean.class);
        // text stored as content, e.g. the compendial text of a collection; the suggestion keeps it as plain string
        put(DataTypeDefinition.CONTENT, String.class);
    }};

    private final Map<Class<?>, Function<String, Object>> typeConverterMapping = new HashMap<>() {{
        put(Long.class, Long::parseLong);
        put(Double.class, Double::parseDouble);
        put(Boolean.class, Boolean::parseBoolean);
    }};

    @Override
    @Permission(value = CCConstants.CCM_VALUE_TOOLPERMISSION_SUGGESTION_WRITE, requiresUser = true)
    public List<PropertySuggestion> createSuggestion(@NodePermission(CCConstants.PERMISSION_READ) String nodeId, SuggestionType type, String version, List<CreateSuggestionRequestDTO> suggestionDtos) {

        suggestionDtos.forEach(x -> {

            if (x.getValue() == null) {
                throw new IllegalArgumentException(x.getPropertyId() + " can't be null");
            }

            PropertyDefinition property = dictionaryComponent.getProperty(QName.createQName(CCConstants.getValidGlobalName(x.getPropertyId())));
            if (property == null) {
                throw new IllegalArgumentException(x.getPropertyId() + " unknown property");
            }

            Class<?> valueClass = x.getValue().getClass();
            Class<?> targetType = typeMapping.get(property.getDataType().getName());
            if (targetType == null) {
                throw new IllegalArgumentException(x.getPropertyId() + " unsupported type " + property.getDataType().getName());
            }

            if (Collection.class.isAssignableFrom(valueClass) || valueClass.isArray()) {
                throw new IllegalArgumentException(x.getPropertyId() + " no support on List objects");
            }

            if (!targetType.isAssignableFrom(valueClass)) {
                if (valueClass == String.class) {
                    Function<String, Object> stringObjectFunction = typeConverterMapping.get(targetType);
                    if (stringObjectFunction != null) {
                        try {
                            x.setValue(stringObjectFunction.apply((String) x.getValue()));
                            return;
                        } catch (Exception e) {
                            log.error("Can't convert {} of type {} to {} on {} because: {}", x.getValue(), valueClass, targetType, x.getPropertyId(), e.getMessage(), e);
                        }
                    }
                }

                if (Number.class.isAssignableFrom(valueClass) && Number.class.isAssignableFrom(targetType)) {
                    return;
                }

                throw new IllegalArgumentException(x.getPropertyId() + " is not assignable to " + targetType.getName());
            }
        });


        List<MongoPropertySuggestion> suggestions = suggestionDtos.stream()
                .map(x -> MongoPropertySuggestion.builder()
                        .nodeId(nodeId)
                        .version(version)
                        .type(type)
                        .propertyId(x.getPropertyId())
                        .value(x.getValue())
                        .status(
                                repository.findByNodeIdAndPropertyIdAndNotStatusAndValue(nodeId, x.getPropertyId(), SuggestionStatus.PENDING, x.getValue()) == null
                                        ? SuggestionStatus.PENDING
                                        : SuggestionStatus.DECLINED)
                        .description(x.getDescription())
                        .confidence(x.getConfidence())
                        .created(new Date())
                        .createdBy(AuthenticationUtil.getFullyAuthenticatedUser())
                        .build())
                .collect(Collectors.toList());
        List<PropertySuggestion> propertySuggestions = repository.saveAny(suggestions);

        touchNode(nodeId);

        return propertySuggestions;
    }


    @Override
    @Permission(value = CCConstants.CCM_VALUE_TOOLPERMISSION_SUGGESTION_WRITE, requiresUser = true)
    public void deleteSuggestions(@NodePermission(CCConstants.PERMISSION_READ) String nodeId, List<String> versions) {
        if (versions == null || versions.isEmpty()) {
            repository.deleteByNodeIdAndCreatedBy(nodeId, AuthenticationUtil.getFullyAuthenticatedUser());
        } else {
            repository.deleteByNodeIdAndCreatedByAndVersionIn(nodeId, AuthenticationUtil.getFullyAuthenticatedUser(), versions);
        }

        touchNode(nodeId);
    }

    @Override
    @Permission(value = CCConstants.CCM_VALUE_TOOLPERMISSION_SUGGESTION_WRITE, requiresUser = true)
    public List<PropertySuggestion> updateStatus(@NodePermission({CCConstants.PERMISSION_WRITE}) String nodeId, List<String> ids, SuggestionStatus status) {
        List<PropertySuggestion> propertySuggestions = repository.updateStatus(nodeId, ids, status, AuthenticationUtil.getFullyAuthenticatedUser(), new Date());
        touchNode(nodeId);
        return propertySuggestions;
    }

    @Override
    @Permission(value = CCConstants.CCM_VALUE_TOOLPERMISSION_SUGGESTION_READ, requiresUser = true)
    public Map<String, List<PropertySuggestion>> getSuggestionsByNodeId(@NodePermission(CCConstants.PERMISSION_READ) String nodeId, List<SuggestionStatus> status) {
        List<PropertySuggestion> propertySuggestions;
        if (status == null || status.isEmpty()) {
            propertySuggestions = repository.findAllByNodeId(nodeId)
                    .stream()
                    .map(PropertySuggestion.class::cast)
                    .toList();
        } else {
            propertySuggestions = repository.findAllByNodeIdAndStatusIn(nodeId, status);
        }

        return propertySuggestions.stream().collect(Collectors.groupingBy(PropertySuggestion::getPropertyId));
    }

    @Override
    public void onIoDeleted(DeleteIoMongoAlfOpLogData actionData) {
        String originalNode = nodeService.getOriginalNode(actionData.getNodeId()).getId();
        List<String> publishedCopies = nodeService.getPublishedCopies(originalNode);
        if (publishedCopies.isEmpty()) {
            List<MongoPropertySuggestion> nodesToDelete = repository.findAllByNodeId(originalNode);
            repository.deleteAll(nodesToDelete);
        }
    }
    
    private void touchNode(String nodeId) {
        AuthenticationUtil.runAsSystem(() -> {
            nodeService.touch(nodeId, true);
            return null;
        });
    }
}
