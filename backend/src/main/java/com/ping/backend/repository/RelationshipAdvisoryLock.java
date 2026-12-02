package com.ping.backend.repository;

import com.ping.backend.entity.UserPair;

public interface RelationshipAdvisoryLock {

    void acquire(UserPair pair);
}
