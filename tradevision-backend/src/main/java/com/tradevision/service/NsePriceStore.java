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
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** The day's 1,000 most traded companies' prices, kept in the database (about 25 KB a day). */
@Component
@RequiredArgsConstructor
class NsePriceStore {

    private static final int KEPT = 1000;

    private final StoredPriceDayRepository repository;

    boolean has(LocalDate day) { return repository.existsById(day.toString()); }

    void save(Day day) { repository.save(new StoredPriceDay(day.date().toString(), pack(day))); }

    /** Up to {@code count} stored days ending at {@code last}, oldest first. */
    List<Day> upTo(LocalDate last, int count) {
        return repository.findByDayLessThanEqualOrderByDayDesc(last.toString(), Limit.of(count)).reversed().stream()
            .map(d -> unpack(LocalDate.parse(d.getDay()), d.getData())).toList();
    }

    void forgetBefore(LocalDate day) { repository.deleteByDayLessThan(day.toString()); }

    static byte[] pack(Day day) {
        List<Bar> bars = day.bySymbol().values().stream().filter(Bar::company)
            .sorted(Comparator.comparingDouble(Bar::value).reversed()).limit(KEPT).toList();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeInt(bars.size());
            for (Bar b : bars) {
                out.writeUTF(b.symbol());
                out.writeUTF(b.isin());
                out.writeFloat(b.open());
                out.writeFloat(b.high());
                out.writeFloat(b.low());
                out.writeFloat(b.close());
                out.writeFloat((float) b.value());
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
                bars.add(new Bar(in.readUTF().intern(), in.readUTF().intern(), true, in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat(), in.readFloat()));
            }
            return Day.of(date, bars);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
