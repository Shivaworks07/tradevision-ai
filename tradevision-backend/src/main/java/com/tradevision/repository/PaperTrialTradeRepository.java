package com.tradevision.repository;

import com.tradevision.model.PaperTrialTrade;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface PaperTrialTradeRepository extends MongoRepository<PaperTrialTrade, String> {}
