package com.example.smartrec.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.smartrec.entity.ObjectAuditLog;

public interface ObjectAuditLogRepository extends JpaRepository<ObjectAuditLog, UUID> {
}
