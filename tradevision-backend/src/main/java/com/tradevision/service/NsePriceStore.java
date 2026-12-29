package com.tradevision.service;

import com.tradevision.model.StoredPriceDay;
import com.tradevision.repository.StoredPriceDayRepository;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Each day's prices, kept in the database. The learning model's past examples were made from exactly
 * these, so leaving any out would show it slightly different facts each evening. That includes the
 * restricted series, where a stock can spend a while.
 */
@Component
@RequiredArgsConstructor
class NsePriceStore {

    /** Rupees traded in the day; below this a price means little. */
    private static final double LEAST_VALUE = 200_000;

    private final StoredPriceDayRepository repository;

    boolean has(LocalDate day) { return repository.existsById(day.toString()); }

    void save(Day day) { repository.save(new StoredPriceDay(day.date().toString(), pack(day))); }

    /** Up to {@code count} stored days ending at {@code last}, oldest first. */
    List<Day> upTo(LocalDate last, int count) {
        return repository.findByDayLessThanEqualOrderByDayDesc(last.toString(), Limit.of(count)).reversed().stream()
            .map(d -> unpack(LocalDate.parse(d.getDay()), d.getData())).toList();
    }

    Optional<LocalDate> newest() { return repository.findFirstByOrderByDayDesc().map(d -> LocalDate.parse(d.getDay())); }

    /** Stored trading days after {@code day}. */
    int daysAfter(String day) { return repository.countByDayGreaterThan(day); }

    void forgetBefore(LocalDate day) { repository.deleteByDayLessThan(day.toString()); }

    static byte[] pack(Day day) {
        List<Bar> bars = day.bySymbol().values().stream().filter(b -> b.value() > LEAST_VALUE).toList();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeInt(bars.size());
            for (Bar b : bars) {
                out.writeUTF(b.symbol());
                out.writeUTF(b.isin());
                out.writeBoolean(b.company());
                out.writeFloat(b.open());
                out.writeFloat(b.high());
                out.writeFloat(b.low());
                out.writeFloat(b.close());
                out.writeDouble(b.value());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    static Day unpack(LocalDate date, byte[] data) {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(data)))) {
            List<Bar> bars = new ArrayList<>();
            for (int n = in.readInt(); n > 0; n--) {
                bars.add(new Bar(in.readUTF().intern(), in.readUTF().intern(), in.readBoolean(), in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat(), in.readDouble()));
            }
            return Day.of(date, bars);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
