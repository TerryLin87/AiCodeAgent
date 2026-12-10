package com.zlh.aiagent.jpa.law;

import com.zlh.aiagent.data.entity.law.ClientAlias;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

@Repository
public interface ClientAliasRepository extends JpaRepository<ClientAlias, Long> {

    List<ClientAlias> findByClientId(Long clientId);

    List<ClientAlias> findByClientIdIn(Collection<Long> clientIds);

    @Transactional
    void deleteByClientId(Long clientId);
}
