package com.distributed.service;

import org.apache.calcite.plan.hep.HepPlanner;
import org.apache.calcite.plan.hep.HepProgram;
import org.apache.calcite.plan.hep.HepProgramBuilder;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.rules.CoreRules;

public class RuleBasedOptimizer {

    public static RelNode apply(RelNode logicalPlan) {

        HepProgram program = new HepProgramBuilder()
                .addRuleInstance(CoreRules.FILTER_TO_CALC)
                .addRuleInstance(CoreRules.PROJECT_TO_CALC)
                .addRuleInstance(CoreRules.FILTER_CALC_MERGE)
                .addRuleInstance(CoreRules.PROJECT_CALC_MERGE)
                .addRuleInstance(CoreRules.JOIN_COMMUTE)
                .addRuleInstance(CoreRules.JOIN_ASSOCIATE)
                .build();

        HepPlanner planner = new HepPlanner(program);
        planner.setRoot(logicalPlan);

        return planner.findBestExp();
    }
}
