package com.tradevision.repository;

import com.tradevision.model.PaperTrialCoin;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface PaperTrialCoinRepository extends MongoRepository<PaperTrialCoin, String> {}
