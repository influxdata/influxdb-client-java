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
package com.influxdb.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.influxdb.client.domain.Organization;
import com.influxdb.client.internal.AbstractInfluxDBClientTest;

import okhttp3.mockwebserver.RecordedRequest;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OrganizationsApiTest extends AbstractInfluxDBClientTest {

    private static final String ORG_ID = "020f755c3c082000";

    private OrganizationsApi organizationsApi;

    @BeforeEach
    protected void setUp() {
        super.setUp();

        organizationsApi = influxDBClient.getOrganizationsApi();
    }

    @Test
    void updateOrganizationUsesDescription() throws InterruptedException {

        mockServer.enqueue(createResponse("{\"id\":\"" + ORG_ID + "\",\"name\":\"old-name\","
                + "\"description\":\"old description\"}", "application/json", false));

        Organization organization = organizationsApi.findOrganizationByID(ORG_ID);
        organization.setName("my-org");
        organization.setDescription("description of org");

        mockServer.enqueue(createResponse("{\"id\":\"" + ORG_ID + "\",\"name\":\"my-org\","
                + "\"description\":\"description of org\"}", "application/json", false));

        organizationsApi.updateOrganization(organization);

        Assertions.assertThat(takeRequest().getMethod()).isEqualTo("GET");

        RecordedRequest request = takeRequest();

        Assertions.assertThat(request.getMethod()).isEqualTo("PATCH");
        Assertions.assertThat(request.getPath()).isEqualTo("/api/v2/orgs/" + ORG_ID);

        JsonObject body = JsonParser.parseString(request.getBody().readUtf8()).getAsJsonObject();

        Assertions.assertThat(body.get("name").getAsString()).isEqualTo("my-org");
        Assertions.assertThat(body.get("description").getAsString()).isEqualTo("description of org");
    }
}
