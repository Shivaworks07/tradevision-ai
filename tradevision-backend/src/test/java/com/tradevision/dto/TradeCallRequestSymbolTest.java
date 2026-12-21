package com.tradevision.dto;

import jakarta.validation.Validation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class TradeCallRequestSymbolTest {

    private static final jakarta.validation.Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private boolean symbolOk(String symbol) {
        TradeCallRequest r = new TradeCallRequest();
        r.setSymbol(symbol);
        return VALIDATOR.validateProperty(r, "symbol").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"RELIANCE", "M&M", "ARE&M", "BAJAJ-AUTO", "BTC/USDT", "TMPV", "^NSEI", "^BSESN", "SMALLCO.BO"})
    @DisplayName("real NSE and crypto symbols are accepted, including ones with & (M&M used to be refused) and the NIFTY 50 and SENSEX indices")
    void accepts(String s) { assertThat(symbolOk(s)).isTrue(); }

    @ParameterizedTest
    @ValueSource(strings = {"", "A B", "<script>", "X;DROP", "ABCDEFGHIJKLMNOPQRSTUVWXYZ", "^^NSEI", "NSE^I", "A.B", "X.NS.BO"})
    @DisplayName("anything else is still refused")
    void refuses(String s) { assertThat(symbolOk(s)).isFalse(); }

    @ParameterizedTest
    @ValueSource(strings = {"LONG", "SHORT"})
    @DisplayName("LONG and SHORT calls can be saved")
    void tradeDirections(String d) {
        TradeCallRequest r = new TradeCallRequest(); r.setDirection(d);
        assertThat(VALIDATOR.validateProperty(r, "direction")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAIT", "", "long"})
    @DisplayName("a WAIT call (no trade) is refused: it used to be tracked as a SHORT")
    void noTradeRefused(String d) {
        TradeCallRequest r = new TradeCallRequest(); r.setDirection(d);
        assertThat(VALIDATOR.validateProperty(r, "direction")).isNotEmpty();
    }
}
