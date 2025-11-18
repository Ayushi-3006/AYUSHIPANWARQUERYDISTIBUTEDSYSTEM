package com.distributed.service;

import org.apache.calcite.rel.RelNode;
import org.springframework.stereotype.Service;

@Service
public class RuleBasedOptimizerService {

    public RelNode applyRules(RelNode logicalPlan) {
        return RuleBasedOptimizer.apply(logicalPlan);
    }
}
