package com.tradevision.repository;

import com.tradevision.model.CallCalibration;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface CallCalibrationRepository extends MongoRepository<CallCalibration, String> {}
