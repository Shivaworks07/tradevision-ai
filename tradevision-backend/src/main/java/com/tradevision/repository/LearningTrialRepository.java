package com.tradevision.repository;

import com.tradevision.model.LearningTrial;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface LearningTrialRepository extends MongoRepository<LearningTrial, String> {}
