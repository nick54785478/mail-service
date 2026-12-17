package com.example.demo.infra.persistence.client.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.demo.infra.persistence.client.entity.MailClientConfigEntity;

@Repository
public interface MailClientConfigRepository extends JpaRepository<MailClientConfigEntity, String> {
}
