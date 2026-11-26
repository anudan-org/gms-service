package org.codealpha.gmsservice.repositories;

import org.codealpha.gmsservice.entities.OrgConfig;
import org.springframework.data.repository.CrudRepository;

public interface OrgConfigRepository extends CrudRepository<OrgConfig,Long> {

  OrgConfig findFirstByGranterIdAndConfigName(Long granterId, String configName);
}
