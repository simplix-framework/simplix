package dev.simplecore.simplix.hibernate.event.isolation;

import dev.simplecore.simplix.core.event.model.EventMessage;
import org.springframework.context.event.EventListener;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Records the entity events its application context receives. */
public class EventCollector {

    final List<EventMessage> events = new CopyOnWriteArrayList<>();

    @EventListener
    void on(EventMessage event) {
        events.add(event);
    }
}
