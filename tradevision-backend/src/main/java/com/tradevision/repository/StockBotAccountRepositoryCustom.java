package com.tradevision.repository;

import com.tradevision.model.StockBotAccount;

/**
 * Updates of only the fields the bot itself writes. A run holds its copy of the account for
 * minutes; saving that whole copy would undo a kill switch or setting the user changed meanwhile.
 */
public interface StockBotAccountRepositoryCustom {
    /** Saves what a run found (last run, scan and sign-in times, monthly picks, notes, errors) and nothing else. */
    void saveRun(StockBotAccount account);

    /** Turns the bot off and nothing else: used when Angel One refuses the sign-in. */
    void pause(String accountId);
}
