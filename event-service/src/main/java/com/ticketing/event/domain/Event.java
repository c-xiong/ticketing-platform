package com.ticketing.event.domain;

import java.time.Instant;
import java.util.List;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import com.ticketing.common.web.ConflictException;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * An event and its lifecycle: DRAFT -> PUBLISHED -> CANCELLED (a DRAFT can also be cancelled).
 * State changes go through methods on the entity, so an illegal transition cannot be written
 * from anywhere else.
 */
@Entity
@Table(name = "events")
public class Event {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "owner_id", nullable = false, updatable = false)
    private long ownerId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false)
    private String description = "";

    @Column(nullable = false, length = 100)
    private String city;

    @Column(name = "starts_at", nullable = false)
    private Instant startsAt;

    @Column(nullable = false)
    private int capacity;

    /** In cents (money is never a float). 0 = free: registering confirms at once. */
    @Column(name = "price_cents", nullable = false)
    private long priceCents;

    /** PostgreSQL text[]; searched with the GIN index ix_events_tags. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(nullable = false, columnDefinition = "text[]")
    private String[] tags = new String[0];

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private EventStatus status = EventStatus.DRAFT;

    /**
     * Optimistic locking. Hibernate adds "AND version = ?" to every UPDATE and increments it;
     * if another transaction changed the row first, 0 rows match and the update fails.
     */
    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Event() {
        // required by JPA
    }

    public Event(long ownerId, String title, String description, String city, Instant startsAt,
                 int capacity, List<String> tags) {
        this.ownerId = ownerId;
        setDetails(title, description, city, startsAt, capacity, tags);
    }

    // ---------- behaviour ----------

    public void updateDetails(String title, String description, String city, Instant startsAt,
                              int capacity, List<String> tags) {
        if (status == EventStatus.CANCELLED) {
            throw new ConflictException("A cancelled event cannot be edited");
        }
        setDetails(title, description, city, startsAt, capacity, tags);
    }

    public void publish() {
        if (status != EventStatus.DRAFT) {
            throw new ConflictException("Only a DRAFT event can be published (current: " + status + ")");
        }
        status = EventStatus.PUBLISHED;
    }

    public void cancel() {
        if (status == EventStatus.CANCELLED) {
            throw new ConflictException("Event is already cancelled");
        }
        status = EventStatus.CANCELLED;
    }

    /** Only drafts may disappear: nobody can have registered for them yet. */
    public void assertDeletable() {
        if (status != EventStatus.DRAFT) {
            throw new ConflictException("Only a DRAFT event can be deleted; cancel it instead");
        }
    }

    /**
     * The price is fixed once the event is published: people may already hold seats at that price,
     * and orders keep the amount they were created with anyway.
     */
    public void setPriceCents(long priceCents) {
        if (priceCents < 0) {
            throw new IllegalArgumentException("price must not be negative");
        }
        if (status != EventStatus.DRAFT && priceCents != this.priceCents) {
            throw new ConflictException("The price cannot change after the event is published");
        }
        this.priceCents = priceCents;
    }

    public boolean isOwnedBy(long userId) {
        return ownerId == userId;
    }

    /** Drafts are private to their owner; published and cancelled events are public. */
    public boolean isVisibleTo(Long userId) {
        return status != EventStatus.DRAFT || (userId != null && isOwnedBy(userId));
    }

    private void setDetails(String title, String description, String city, Instant startsAt,
                            int capacity, List<String> tags) {
        this.title = title;
        this.description = description == null ? "" : description;
        this.city = city;
        this.startsAt = startsAt;
        this.capacity = capacity;
        this.tags = Tags.normalize(tags);
    }

    // ---------- getters ----------

    public Long getId() { return id; }
    public long getOwnerId() { return ownerId; }
    public String getTitle() { return title; }
    public String getDescription() { return description; }
    public String getCity() { return city; }
    public Instant getStartsAt() { return startsAt; }
    public int getCapacity() { return capacity; }
    public long getPriceCents() { return priceCents; }
    public boolean isPaid() { return priceCents > 0; }
    public List<String> getTags() { return List.of(tags); }
    public EventStatus getStatus() { return status; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
