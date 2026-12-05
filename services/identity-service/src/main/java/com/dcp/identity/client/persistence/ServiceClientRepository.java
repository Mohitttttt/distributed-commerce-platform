package com.dcp.identity.client.persistence;

import com.dcp.identity.client.domain.ServiceClient;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ServiceClientRepository extends JpaRepository<ServiceClient, String> {
}
