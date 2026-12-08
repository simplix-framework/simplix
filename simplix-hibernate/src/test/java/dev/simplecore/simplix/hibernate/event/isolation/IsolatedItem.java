package dev.simplecore.simplix.hibernate.event.isolation;

import dev.simplecore.simplix.core.entity.annotation.EntityEventConfig;
import dev.simplecore.simplix.hibernate.event.EntityEventPublishingListener;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "isolated_items")
@EntityListeners(EntityEventPublishingListener.class)
@EntityEventConfig(onCreate = "ISOLATED_CREATED", onUpdate = "ISOLATED_UPDATED", onDelete = "ISOLATED_DELETED")
public class IsolatedItem {

    @Id
    @GeneratedValue
    private Long id;

    private String name;

    protected IsolatedItem() {
    }

    public IsolatedItem(String name) {
        this.name = name;
    }

    public Long getId() {
        return id;
    }

    public void setName(String name) {
        this.name = name;
    }
}
