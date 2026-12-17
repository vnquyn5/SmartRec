package com.example.smartrec.entity;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.type.SqlTypes;

import com.example.smartrec.enums.ObjectState;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Audit metadata for registry changes; callers must not include artifact content. */
@Entity
@Table(name = "object_audit_log", indexes = @Index(
        name = "idx_object_audit_log_object_id", columnList = "object_id,created_at"))
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ObjectAuditLog {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "object_id", nullable = false)
    private UUID objectId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "object_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_object_audit_log_object"))
    private ObjectRegistry object;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_state", length = 30)
    private ObjectState fromState;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_state", nullable = false, length = 30)
    private ObjectState toState;

    @Column(name = "performed_by")
    private UUID performedBy;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "performed_by", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_object_audit_log_actor"))
    @OnDelete(action = OnDeleteAction.SET_NULL)
    private User performer;

    @Column(name = "reason", length = 500)
    private String reason;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "context_metadata")
    private String contextMetadata;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
}
