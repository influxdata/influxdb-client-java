/*
 * The MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package com.influxdb.client.internal;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import com.influxdb.Cancellable;
import com.influxdb.client.InfluxQLQueryApi;
import com.influxdb.client.domain.InfluxQLQuery;
import com.influxdb.client.service.InfluxQLQueryService;
import com.influxdb.internal.AbstractQueryApi;
import com.influxdb.query.InfluxQLQueryResult;
import com.influxdb.utils.Arguments;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonIOException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSyntaxException;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import retrofit2.Call;

public class InfluxQLQueryApiImpl extends AbstractQueryApi implements InfluxQLQueryApi {

    private final InfluxQLQueryService service;

    public InfluxQLQueryApiImpl(@Nonnull final InfluxQLQueryService service) {

        Arguments.checkNotNull(service, "service");

        this.service = service;
    }

    @Nonnull
    @Override
    public InfluxQLQueryResult query(@Nonnull final InfluxQLQuery influxQLQuery) {
        return query(influxQLQuery, influxQLQuery.getAcceptHeader(), null);
    }

    @Nonnull
    @Override
    public InfluxQLQueryResult query(@Nonnull final InfluxQLQuery influxQLQuery,
                                     @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor) {
        return query(influxQLQuery, influxQLQuery.getAcceptHeader(), valueExtractor);
    }

    @Nonnull
    @Override
    public InfluxQLQueryResult queryCSV(@Nonnull final InfluxQLQuery influxQLQuery) {
        return query(influxQLQuery, InfluxQLQuery.AcceptHeader.CSV, null);
    }

    @Override
    public InfluxQLQueryResult queryCSV(@Nonnull final InfluxQLQuery influxQLQuery,
                                        @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor) {
        return query(influxQLQuery, InfluxQLQuery.AcceptHeader.CSV, valueExtractor);

    }

    @Nonnull
    @Override
    public InfluxQLQueryResult queryJSON(@Nonnull final InfluxQLQuery influxQLQuery) {
        return query(influxQLQuery, InfluxQLQuery.AcceptHeader.JSON, null);
    }

    @Nonnull
    @Override
    public InfluxQLQueryResult queryJSON(@Nonnull final InfluxQLQuery influxQLQuery,
                                         @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor) {
        return query(influxQLQuery, InfluxQLQuery.AcceptHeader.JSON, valueExtractor);

    }


    @Nonnull
    private InfluxQLQueryResult query(
            @Nonnull final InfluxQLQuery influxQlQuery,
            @Nullable final InfluxQLQuery.AcceptHeader accept,
            @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor
    ) {
        Call<ResponseBody> call = service.query(
                influxQlQuery.getCommand(),
                influxQlQuery.getDatabase(),
                influxQlQuery.getRetentionPolicy(),
                influxQlQuery.getPrecision() != null ? influxQlQuery.getPrecision().getSymbol() : null,
                null,
          accept != null ? accept.getVal() : InfluxQLQuery.AcceptHeader.JSON.getVal());

        AtomicReference<InfluxQLQueryResult> atomicReference = new AtomicReference<>();
        BiConsumer<Cancellable, BufferedSource> consumer = (cancellable, bufferedSource) -> {
            try {
                InfluxQLQueryResult result = parseResponse(bufferedSource,
                  cancellable,
                  accept,
                  valueExtractor);
                atomicReference.set(result);
            } catch (IOException e) {
                ERROR_CONSUMER.accept(e);
            }
        };
        query(call, consumer, ERROR_CONSUMER, EMPTY_ACTION, false);
        return atomicReference.get();
    }

    private InfluxQLQueryResult parseResponse(
            @Nonnull final BufferedSource bufferedSource,
            @Nonnull final Cancellable cancellable,
            @Nonnull final InfluxQLQuery.AcceptHeader accept,
            @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor) throws IOException {

        Arguments.checkNotNull(bufferedSource, "bufferedSource");

        try (Reader reader = new InputStreamReader(bufferedSource.inputStream(), StandardCharsets.UTF_8)) {
            if (accept == InfluxQLQuery.AcceptHeader.CSV) {
              return readInfluxQLCSVResult(reader, cancellable, valueExtractor);
            }
            return readInfluxQLJsonResult(reader, cancellable, valueExtractor);
        }
    }

    static InfluxQLQueryResult readInfluxQLCSVResult(
            @Nonnull final Reader reader,
            @Nonnull final Cancellable cancellable,
            @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor
    ) throws IOException {
        List<InfluxQLQueryResult.Result> results = new ArrayList<>();
        Map<List<Object>, InfluxQLQueryResult.Series> series = null;
        Map<String, Integer> headerCols = null;
        final int nameCol = 0;
        final int tagsCol = 1;
        // The first 2 columns are static (`name`, `tags`) and got skipped.
        // All other columns are dynamically parsed
        final int dynamicColumnsStartIndex = 2;

        try (CSVParser parser = new CSVParser(reader, CSVFormat.DEFAULT.builder().setIgnoreEmptyLines(false).build())) {
            for (CSVRecord csvRecord : parser) {
                if (cancellable.isCancelled()) {
                    break;
                }
                int resultIndex = results.size();
                if (csvRecord.size() == 1 && csvRecord.get(0).equals("")) {
                    if (series != null) {
                        InfluxQLQueryResult.Result result = new InfluxQLQueryResult.Result(
                                resultIndex,
                                new ArrayList<>(series.values())
                        );
                        results.add(result);
                    }
                    series = null;
                    continue;
                }

                if (series == null) {

                    List<String> header = csvRecord.toList();
                    headerCols = new LinkedHashMap<>();
                    for (int col = dynamicColumnsStartIndex; col < header.size(); col++) {
                        String colName = header.get(col);
                        headerCols.put(colName, col - dynamicColumnsStartIndex);
                    }
                    series = new LinkedHashMap<>();

                } else {
                    String name = csvRecord.get(nameCol);
                    Map<String, String> finalTags = parseTags(csvRecord.get(tagsCol));
                    Map<String, Integer> finalHeaderCols = headerCols;
                    InfluxQLQueryResult.Series serie = series.computeIfAbsent(
                            Arrays.asList(name, finalTags),
                            n -> new InfluxQLQueryResult.Series(name, finalTags, finalHeaderCols)
                    );
                    Object[] values = headerCols.entrySet().stream().map(entry -> {
                        String value = csvRecord.get(entry.getValue() + dynamicColumnsStartIndex);
                        if (valueExtractor != null) {
                            return valueExtractor.extractValue(entry.getKey(), value, resultIndex, serie.getName());
                        }
                        return value;
                    }).toArray();
                    InfluxQLQueryResult.Series.Record record = serie.new Record(values);
                    serie.addRecord(record);
                }
            }
        }
        if (series != null) {
            InfluxQLQueryResult.Result result = new InfluxQLQueryResult.Result(
                    results.size(),
                    new ArrayList<>(series.values())
            );
            results.add(result);
        }
        return new InfluxQLQueryResult(results);
    }

    private static Map<String, String> parseTags(@Nonnull final String value) {
        final Map<String, String> tags = new HashMap<>();
        if (value.isEmpty()) {
            return tags;
        }

        StringBuilder currentKey  = new StringBuilder();
        StringBuilder currentValue = new StringBuilder();
        boolean inValue = false;
        boolean escaped = false;

        for (int i = 0; i < value.length(); i++) {
            char currentChar = value.charAt(i);

            char nextChar = '\u0000';
            if (i != value.length() - 1) {
                nextChar = value.charAt(i + 1);
            }


            if (escaped) {
                // current character is escaped - treat it as a literal
                if (inValue) {
                    currentValue.append(currentChar);
                } else {
                    currentKey.append(currentChar);
                }
                escaped = false;
                continue;
            }

            if (currentChar == '\\') {
                // start escape sequence
                // don't preserve escape character
                escaped = true;
                continue;
            }

            if (!inValue && currentChar == '=') {
                // unescaped '=' marks copula
                inValue = true;
                continue;
            }

            // host=A,location=vancouver, BC,model, uid=droid, C3PO,region=west
            // nextChar != ' ' to accommodate cases like the string above,
            // where the comma is followed by a space.
            // It will be parsed to 4 tag pairs
            // "host"="A"
            // "location"="vancouver, BC"
            // "model, uid"="droid, C3PO"
            // "region"="west"
            if (inValue && currentChar == ',' && nextChar != ' ') {
                // unescaped comma separates key value pairs
                // finalize
                String key = currentKey.toString();
                String val = currentValue.toString();
                if (!key.isEmpty()) {
                    tags.put(key, val);
                }
                currentKey.setLength(0);
                currentValue.setLength(0);
                inValue = false;
                continue;
            }

            if (inValue) {
                currentValue.append(currentChar);
            } else {
                currentKey.append(currentChar);
            }
        }

        // finalize last key/value pair if any
        String key =  currentKey.toString();
        String val = currentValue.toString();
        if (inValue && !key.isEmpty()) {
            tags.put(key, val);
        }

        return tags;
    }

    static InfluxQLQueryResult readInfluxQLJsonResult(
      @Nonnull final Reader reader,
      @Nonnull final Cancellable cancellable,
      @Nullable final InfluxQLQueryResult.Series.ValueExtractor valueExtractor
    ) {

        Gson gson = new GsonBuilder()
          .registerTypeAdapter(InfluxQLQueryResult.class, new ResultsDeserializer(cancellable))
          .registerTypeAdapter(InfluxQLQueryResult.Result.class, new ResultDeserializer(valueExtractor))
          .create();

        try {
            return gson.fromJson(reader, InfluxQLQueryResult.class);
        } catch (JsonSyntaxException | JsonIOException jse) {
            ERROR_CONSUMER.accept(jse);
            return null;
        }
    }

    public static class ResultsDeserializer implements JsonDeserializer<InfluxQLQueryResult> {

        Cancellable cancellable;

        public ResultsDeserializer(final Cancellable cancellable) {
            this.cancellable = cancellable;
        }

        @Override
        public InfluxQLQueryResult deserialize(
          final JsonElement elem,
          final Type type,
          final JsonDeserializationContext ctx) throws JsonParseException {
            List<InfluxQLQueryResult.Result> results = new ArrayList<>();
            JsonObject result = elem.getAsJsonObject();
            if (result.has("results")) {
                JsonArray jsonArray = result.get("results").getAsJsonArray();
                for (JsonElement jsonElement : jsonArray) {
                    if (cancellable.isCancelled()) {
                        break;
                    }
                    results.add(ctx.deserialize(jsonElement, InfluxQLQueryResult.Result.class));
                }
            }
            return new InfluxQLQueryResult(results);
        }
    }

    public static class ResultDeserializer implements JsonDeserializer<InfluxQLQueryResult.Result> {

        InfluxQLQueryResult.Series.ValueExtractor extractor;

        public ResultDeserializer(final InfluxQLQueryResult.Series.ValueExtractor extractor) {
            this.extractor = extractor;
        }

        @Override
        public InfluxQLQueryResult.Result deserialize(
          final JsonElement elem,
          final Type type,
          final JsonDeserializationContext ctx) throws JsonParseException {
            JsonObject eobj = elem.getAsJsonObject();
            int id = eobj.get("statement_id").getAsInt();
            String error = null;
            if (eobj.has("error") && !eobj.get("error").isJsonNull()) {
                error = eobj.get("error").getAsString();
            }
            List<InfluxQLQueryResult.Series> series = new ArrayList<>();
            JsonArray seriesArray = eobj.getAsJsonArray("series");
            if (seriesArray != null) {
                for (JsonElement jserie : seriesArray) {
                    JsonObject sobj = jserie.getAsJsonObject();
                    String name = sobj.getAsJsonObject().get("name").getAsString();
                    Map<String, Integer> columns = new LinkedHashMap<>();
                    Map<String, String> tags = null;
                    // Handle columns
                    JsonArray jac = sobj.get("columns").getAsJsonArray();
                    final AtomicInteger count = new AtomicInteger(0);
                    jac.forEach(e -> {
                        columns.put(e.getAsString(), count.getAndIncrement());
                    });

                    InfluxQLQueryResult.Series serie = null;
                    // Handle tags - if they exist
                    if (sobj.get("tags") != null) {
                        JsonObject tagsObj = sobj.get("tags").getAsJsonObject();
                        tags = new LinkedHashMap<>();
                        for (String key : tagsObj.keySet()) {
                            tags.put(key, tagsObj.get(key).getAsString());
                        }
                        serie = new InfluxQLQueryResult.Series(name, tags, columns);
                    } else {
                        serie = new InfluxQLQueryResult.Series(name, columns);
                    }
                    JsonArray jvals = sobj.get("values").getAsJsonArray();
                    if (jvals != null) {
                        for (JsonElement jval : jvals) {
                            List<Object> values = new ArrayList<>();
                            JsonArray jae = jval.getAsJsonArray();
                            int index = 0;
                            for (JsonElement je : jae) {
                                List<String> columnKeys = new ArrayList<>(serie.getColumns().keySet());
                                if (extractor != null) {
                                    String stringVal = je.getAsString();
                                    Object ov = extractor.extractValue(
                                      columnKeys.get(index),
                                      stringVal,
                                      id,
                                      serie.getName());
                                    values.add(ov);
                                } else {
                                    values.add(je.getAsString());
                                }
                                index++;
                            }
                            serie.addRecord(serie.new Record(values.toArray()));
                        }
                    }
                    series.add(serie);
                }
            }
            return new InfluxQLQueryResult.Result(id, series, error);
        }
    }
}
