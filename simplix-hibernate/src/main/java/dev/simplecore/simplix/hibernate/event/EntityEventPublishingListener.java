package dev.simplecore.simplix.hibernate.event;

import dev.simplecore.simplix.core.entity.EntityEventPayloadProvider;
import dev.simplecore.simplix.core.entity.SoftDeletable;
import dev.simplecore.simplix.core.entity.SimpliXBaseEntity;
import dev.simplecore.simplix.core.entity.annotation.EntityEventConfig;
import dev.simplecore.simplix.core.event.EventContext;
import dev.simplecore.simplix.core.event.model.EventMessage;
import jakarta.persistence.Id;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostUpdate;
import jakarta.persistence.PreRemove;
import jakarta.persistence.PreUpdate;
import org.hibernate.engine.spi.EntityEntry;
import org.hibernate.engine.spi.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.hibernate.persister.entity.EntityPersister;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JPA Entity Listener that publishes {@link EventMessage} events for entity lifecycle changes.
 * <p>
 * This listener detects entities annotated with {@link EntityEventConfig} and publishes
 * events via Spring's {@link ApplicationEventPublisher}. It supports:
 * <ul>
 *   <li>Dirty property tracking for UPDATE events</li>
 *   <li>Soft delete detection via {@link SoftDeletable}</li>
 *   <li>Event suppression via {@link EventContext}</li>
 *   <li>Property filtering ({@code ignoreProperties}/{@code watchProperties})</li>
 *   <li>Security context propagation (actor ID from SecurityContextHolder)</li>
 * </ul>
 *
 * <p>
 * Register this listener on entities (or a base entity class):
 * <pre>{@code
 * @Entity
 * @EntityListeners(EntityEventPublishingListener.class)
 * @EntityEventConfig(onCreate = "USER_CREATED")
 * public class User extends BaseEntity { ... }
 * }</pre>
 *
 * <p>
 * An event goes to the application context the entity's {@link EntityManagerFactory} belongs to,
 * also when several contexts live in one JVM (a test suite keeps them cached). The Spring bean of
 * this class records its context's publisher under its context's factory when the context starts
 * and removes it when the context closes. At each callback the listener looks for the recorded
 * factory whose transactional session holds the entity and publishes to that factory's context.
 * This serves an instance Hibernate takes from Spring's bean container and one Hibernate creates
 * itself, which happens when the factory is built with a vendor adapter that is not a bean.
 * When no such session is found (an {@code EntityManager} outside a Spring transaction), the
 * publisher injected into, or set on, the instance is used, and otherwise the only recorded one;
 * with several recorded and none of them holding the entity, no event is published.
 */
@Component
public class EntityEventPublishingListener implements InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(EntityEventPublishingListener.class);

    /** The publisher of each running context, under the factory of that context. */
    private static final Map<EntityManagerFactory, ApplicationEventPublisher> PUBLISHERS = new ConcurrentHashMap<>();

    private ApplicationEventPublisher applicationEventPublisher;
    private EntityManagerFactory entityManagerFactory;

    /**
     * ThreadLocal to store dirty properties captured in @PreUpdate.
     * Uses IdentityHashMap for reference-equality semantics.
     */
    private static final ThreadLocal<IdentityHashMap<Object, Set<String>>> PRE_UPDATE_DIRTY_PROPS =
        ThreadLocal.withInitial(IdentityHashMap::new);

    /** The publisher of this instance's context, injected by Spring. */
    @Autowired
    public void setApplicationEventPublisher(ApplicationEventPublisher publisher) {
        this.applicationEventPublisher = publisher;
    }

    /** The factory of this instance's context, injected by Spring. */
    @Autowired
    public void setEntityManagerFactory(EntityManagerFactory emf) {
        this.entityManagerFactory = emf;
    }

    /** Records this context's publisher under its factory, for the instances Hibernate creates. */
    @Override
    public void afterPropertiesSet() {
        if (entityManagerFactory != null && applicationEventPublisher != null) {
            PUBLISHERS.put(entityManagerFactory, applicationEventPublisher);
        }
    }

    /** Forgets this context's publisher when the context closes. */
    @Override
    public void destroy() {
        if (entityManagerFactory != null && applicationEventPublisher != null) {
            PUBLISHERS.remove(entityManagerFactory, applicationEventPublisher);
        }
    }

    // --- JPA Callbacks ---

    @PreUpdate
    public void onPreUpdate(Object entity) {
        Target target = targetOf(entity);
        if (!shouldPublish(target, entity)) return;

        EntityEventConfig config = getConfig(entity);
        if (config == null || !config.publishUpdate()) return;

        // Skip dirty check for soft-deleted entities (will be handled as DELETE in @PostUpdate)
        if (entity instanceof SoftDeletable sd && sd.isDeleted()) return;

        Set<String> dirtyProperties = resolveDirtyProperties(target.factory(), entity);
        if (dirtyProperties == null || dirtyProperties.isEmpty()) return;

        Set<String> filtered = applyPropertyFilter(dirtyProperties, config);
        if (!filtered.isEmpty()) {
            PRE_UPDATE_DIRTY_PROPS.get().put(entity, filtered);
        }
    }

    @PostPersist
    public void onPostPersist(Object entity) {
        Target target = targetOf(entity);
        if (!shouldPublish(target, entity)) return;

        EntityEventConfig config = getConfig(entity);
        if (config == null || !config.publishCreate()) return;

        publishEvent(target, config.onCreate(), entity, null, null);
    }

    @PostUpdate
    public void onPostUpdate(Object entity) {
        Target target = targetOf(entity);
        if (!shouldPublish(target, entity)) return;

        EntityEventConfig config = getConfig(entity);
        if (config == null) return;

        // Soft delete detection: @SQLDelete causes @PostUpdate instead of @PostRemove
        if (entity instanceof SoftDeletable sd && sd.isDeleted()) {
            if (!config.publishDelete()) return;

            Map<String, Object> extraMetadata = new HashMap<>();
            extraMetadata.put("softDelete", true);
            publishEvent(target, config.onDelete(), entity, null, extraMetadata);
            return;
        }

        // Retrieve dirty properties captured in @PreUpdate
        Set<String> dirtyProperties = PRE_UPDATE_DIRTY_PROPS.get().remove(entity);
        if (dirtyProperties == null || dirtyProperties.isEmpty()) return;

        publishEvent(target, config.onUpdate(), entity, dirtyProperties, null);
    }

    /**
     * Publishes the DELETE event at @PreRemove time, while the entity graph is still
     * alive, so payload snapshots ({@code getEventPayloadData()}) can carry pre-delete
     * data (parent FKs, controller routing). Soft deletes via {@code em.remove} on
     * {@code @SQLDelete} entities also pass through here exactly once - the
     * {@code @PostUpdate} soft-delete branch only covers manual flag updates.
     */
    @PreRemove
    public void onPreRemove(Object entity) {
        Target target = targetOf(entity);
        if (!shouldPublish(target, entity)) return;

        EntityEventConfig config = getConfig(entity);
        if (config == null || !config.publishDelete()) return;

        publishEvent(target, config.onDelete(), entity, null, null);
    }

    // --- Internal methods ---

    /** The publisher an entity's event goes to, and the factory its dirty state is read from. */
    private record Target(ApplicationEventPublisher publisher, EntityManagerFactory factory) {}

    /**
     * The context of the entity: the recorded factory whose transactional session holds it; without
     * one, this instance's own publisher and factory; without those, the only recorded context.
     */
    private Target targetOf(Object entity) {
        for (Map.Entry<EntityManagerFactory, ApplicationEventPublisher> recorded : PUBLISHERS.entrySet()) {
            if (holds(recorded.getKey(), entity)) {
                return new Target(recorded.getValue(), recorded.getKey());
            }
        }
        if (applicationEventPublisher != null) {
            return new Target(applicationEventPublisher, entityManagerFactory);
        }
        if (PUBLISHERS.size() == 1) {
            Map.Entry<EntityManagerFactory, ApplicationEventPublisher> only = PUBLISHERS.entrySet().iterator().next();
            return new Target(only.getValue(), only.getKey());
        }
        return null;
    }

    /** Whether the session the factory has bound to the current transaction holds the entity. */
    private static boolean holds(EntityManagerFactory factory, Object entity) {
        if (!(TransactionSynchronizationManager.getResource(factory) instanceof EntityManagerHolder holder)) {
            return false;
        }
        SessionImplementor session = holder.getEntityManager().unwrap(SessionImplementor.class);
        return session.getPersistenceContextInternal().getEntry(entity) != null;
    }

    private boolean shouldPublish(Target target, Object entity) {
        if (target == null) return false;
        if (EventContext.isEventsSuppressed()) return false;
        EntityEventConfig config = getConfig(entity);
        return config != null && config.enabled();
    }

    private EntityEventConfig getConfig(Object entity) {
        // Use Spring AnnotationUtils to traverse @MappedSuperclass / interface hierarchy.
        // A subclass-level @EntityEventConfig still takes precedence (direct annotation first).
        return AnnotationUtils.findAnnotation(entity.getClass(), EntityEventConfig.class);
    }

    private void publishEvent(Target target, String eventType, Object entity, Set<String> changedProperties,
            Map<String, Object> extraMetadata) {
        EntityEventConfig config = getConfig(entity);
        boolean failOnError = config == null || config.failOnError();
        try {
            Map<String, Object> metadata = buildMetadata(extraMetadata);
            Map<String, Object> payload = buildPayload(entity);

            Object entityId = resolveEntityId(entity);
            String aggregateId = entityId != null ? String.valueOf(entityId) : null;
            String aggregateType = entity.getClass().getSimpleName();

            EventMessage event = new EventMessage(
                aggregateId, aggregateType, eventType,
                payload, metadata, changedProperties, Instant.now()
            );

            target.publisher().publishEvent(event);

            log.trace("Published entity event: type={}, aggregate={}, id={}",
                eventType, aggregateType, aggregateId);
        } catch (RuntimeException e) {
            // failOnError=true (default) propagates the failure so the commit-time flush
            // aborts the transaction, preserving outbox atomicity. failOnError=false keeps
            // the business commit intact for best-effort events.
            if (failOnError) {
                throw e;
            }
            log.error("Failed to publish entity event (best-effort, transaction not aborted): type={}, entity={}",
                eventType, entity.getClass().getSimpleName(), e);
        }
    }

    /**
     * Resolve dirty properties by comparing loaded state with current entity values.
     * Called during @PreUpdate when EntityEntry.loadedState still reflects the old values.
     */
    private Set<String> resolveDirtyProperties(EntityManagerFactory factory, Object entity) {
        if (factory == null) return null;

        try {
            EntityManager em = EntityManagerFactoryUtils.getTransactionalEntityManager(factory);
            if (em == null) return null;

            SessionImplementor session = em.unwrap(SessionImplementor.class);
            PersistenceContext pc = session.getPersistenceContextInternal();
            EntityEntry entry = pc.getEntry(entity);

            if (entry == null) return null;

            EntityPersister persister = entry.getPersister();
            String[] propertyNames = persister.getPropertyNames();
            Object[] loadedState = entry.getLoadedState();

            if (loadedState == null) return null;

            Object[] currentState = persister.getValues(entity);

            Set<String> dirty = new LinkedHashSet<>();
            for (int i = 0; i < propertyNames.length; i++) {
                if (!Objects.equals(loadedState[i], currentState[i])) {
                    dirty.add(propertyNames[i]);
                }
            }

            return dirty;
        } catch (Exception e) {
            log.warn("Failed to resolve dirty properties for entity: {}",
                entity.getClass().getSimpleName(), e);
            return null;
        }
    }

    /**
     * Apply ignoreProperties / watchProperties filtering.
     */
    private Set<String> applyPropertyFilter(Set<String> dirty, EntityEventConfig config) {
        if (config.watchProperties().length > 0) {
            Set<String> watch = Set.of(config.watchProperties());
            Set<String> filtered = new LinkedHashSet<>();
            for (String prop : dirty) {
                if (watch.contains(prop)) {
                    filtered.add(prop);
                }
            }
            return filtered;
        }

        if (config.ignoreProperties().length > 0) {
            Set<String> ignore = Set.of(config.ignoreProperties());
            Set<String> filtered = new LinkedHashSet<>();
            for (String prop : dirty) {
                if (!ignore.contains(prop)) {
                    filtered.add(prop);
                }
            }
            return filtered;
        }

        return dirty;
    }

    private Map<String, Object> buildMetadata(Map<String, Object> extraMetadata) {
        Map<String, Object> metadata = new HashMap<>();

        // Security context propagation (optional - works only when Spring Security is on classpath)
        try {
            Object securityContext = Class.forName("org.springframework.security.core.context.SecurityContextHolder")
                .getMethod("getContext")
                .invoke(null);
            if (securityContext != null) {
                Object authentication = securityContext.getClass().getMethod("getAuthentication").invoke(securityContext);
                if (authentication != null) {
                    String actorId = resolveActorId(authentication);
                    if (actorId != null) {
                        metadata.put("actorId", actorId);
                    }
                }
            }
        } catch (Exception ignored) {
            // Spring Security not available or no authentication context
        }

        // MDC request context
        String requestId = MDC.get("requestId");
        if (requestId != null) {
            metadata.put("requestId", requestId);
        }

        // Merge extra metadata
        if (extraMetadata != null) {
            metadata.putAll(extraMetadata);
        }

        return metadata;
    }

    /**
     * Resolves the actor identifier from the authentication principal.
     * <p>
     * Tries {@code getUserId()} first (for principals implementing a user-id-provider pattern),
     * then falls back to {@code authentication.getName()}.
     */
    private String resolveActorId(Object authentication) throws Exception {
        Object principal = authentication.getClass().getMethod("getPrincipal").invoke(authentication);
        if (principal != null) {
            // Try getUserId() — preferred: returns stable UUID rather than mutable username
            try {
                Object userId = principal.getClass().getMethod("getUserId").invoke(principal);
                if (userId != null) {
                    return userId.toString();
                }
            } catch (NoSuchMethodException ignored) {
                // Principal does not implement getUserId()
            }
        }

        // Fallback to authentication.getName()
        Object name = authentication.getClass().getMethod("getName").invoke(authentication);
        return name != null ? name.toString() : null;
    }

    private Map<String, Object> buildPayload(Object entity) {
        Map<String, Object> payload = new HashMap<>();

        Object entityId = resolveEntityId(entity);
        if (entityId != null) {
            payload.put("id", entityId);
        }

        payload.put("className", entity.getClass().getSimpleName());

        // Custom payload from EntityEventPayloadProvider
        if (entity instanceof EntityEventPayloadProvider provider) {
            Map<String, Object> customPayload = provider.getEventPayloadData();
            if (customPayload != null) {
                payload.putAll(customPayload);
            }
        }

        return payload;
    }

    /**
     * Resolve the entity's primary key value.
     * Tries SimpliXBaseEntity.getId() first, then falls back to @Id field scanning.
     */
    private Object resolveEntityId(Object entity) {
        if (entity instanceof SimpliXBaseEntity<?> base) {
            return base.getId();
        }

        // Fallback: scan for @Id annotated field
        Class<?> clazz = entity.getClass();
        while (clazz != null && !clazz.equals(Object.class)) {
            for (Field field : clazz.getDeclaredFields()) {
                if (field.isAnnotationPresent(Id.class)) {
                    field.setAccessible(true);
                    try {
                        return field.get(entity);
                    } catch (IllegalAccessException e) {
                        return null;
                    }
                }
            }
            clazz = clazz.getSuperclass();
        }
        return null;
    }
}
