package com.tradevision.repository;

import com.tradevision.model.PushVapidKey;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface PushVapidKeyRepository extends MongoRepository<PushVapidKey, String> {}
