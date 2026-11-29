/*
 * Copyright (C) 2026 Philip Helger (www.helger.com)
 * philip[at]helger[dot]com
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.helger.phorm.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import org.jspecify.annotations.NonNull;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.helger.diver.api.coord.DVRCoordinate;
import com.helger.http.CHttp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Test class for the PDF reports of {@link PhormClient}.
 *
 * @author Philip Helger
 */
public final class PhormClientPdfTest
{
  private static final byte [] PDF = "%PDF-1.6\nnot really a PDF\n%%EOF\n".getBytes (StandardCharsets.US_ASCII);
  private static final byte [] PAYLOAD = "<Invoice/>".getBytes (StandardCharsets.UTF_8);

  private HttpServer m_aServer;
  private volatile String m_sLastAccept;
  private volatile String m_sLastURI;

  private void _send (@NonNull final HttpExchange aExchange,
                      final int nStatusCode,
                      @NonNull final String sContentType,
                      final byte @NonNull [] aBody) throws IOException
  {
    m_sLastAccept = aExchange.getRequestHeaders ().getFirst ("Accept");
    m_sLastURI = aExchange.getRequestURI ().toString ();
    aExchange.getRequestBody ().readAllBytes ();
    aExchange.getResponseHeaders ().add ("Content-Type", sContentType);
    aExchange.sendResponseHeaders (nStatusCode, aBody.length == 0 ? -1 : aBody.length);
    try (final OutputStream aOS = aExchange.getResponseBody ())
    {
      aOS.write (aBody);
    }
  }

  @Before
  public void startServer () throws IOException
  {
    m_aServer = HttpServer.create (new InetSocketAddress (InetAddress.getLoopbackAddress (), 0), 0);
    // The API path selects the behaviour
    m_aServer.createContext ("/valid", x -> _send (x, CHttp.HTTP_OK, "application/pdf", PDF));
    m_aServer.createContext ("/invalid", x -> _send (x, CHttp.HTTP_BAD_REQUEST, "application/pdf", PDF));
    // phorm before 2.3.0 ignores the PDF request and answers with JSON
    m_aServer.createContext ("/old",
                             x -> _send (x,
                                         CHttp.HTTP_OK,
                                         "application/json;charset=utf-8",
                                         "{\"success\":true}".getBytes (StandardCharsets.UTF_8)));
    m_aServer.createContext ("/empty", x -> _send (x, CHttp.HTTP_OK, "application/pdf", new byte [0]));
    m_aServer.createContext ("/broken",
                             x -> _send (x,
                                         CHttp.HTTP_INTERNAL_SERVER_ERROR,
                                         "text/plain;charset=utf-8",
                                         "boom".getBytes (StandardCharsets.UTF_8)));
    m_aServer.start ();
  }

  @After
  public void stopServer ()
  {
    m_aServer.stop (0);
  }

  @NonNull
  private PhormClient _createClient (@NonNull final String sAPIPath)
  {
    return PhormClient.builder ()
                      .baseURL ("http://localhost:" + m_aServer.getAddress ().getPort ())
                      .apiPath (sAPIPath)
                      .build ();
  }

  private void _assertError (@NonNull final String sAPIPath,
                             @NonNull final EPhormErrorType eExpectedErrorType,
                             @NonNull final String sExpectedMessagePart)
  {
    try (final PhormClient aClient = _createClient (sAPIPath))
    {
      aClient.determineAndValidateAsPdf (PAYLOAD);
      fail ("Expected a PhormClientException");
    }
    catch (final PhormClientException ex)
    {
      assertEquals (eExpectedErrorType, ex.getErrorType ());
      assertTrue (ex.getMessage (), ex.getMessage ().contains (sExpectedMessagePart));
    }
  }

  @Test
  public void testValid () throws PhormClientException
  {
    try (final PhormClient aClient = _createClient ("/valid"))
    {
      assertArrayEquals (PDF, aClient.validateAsPdf (DVRCoordinate.parseOrNull ("com.example:invoice:1.2.3"), PAYLOAD));
      assertEquals ("application/pdf", m_sLastAccept);
      assertEquals ("/valid/validate/com.example:invoice:1.2.3", m_sLastURI);

      assertArrayEquals (PDF, aClient.determineAndValidateAsPdf (PAYLOAD));
      assertEquals ("/valid/dd_and_validate", m_sLastURI);

      assertArrayEquals (PDF, aClient.hybridValidateAsPdf (PDF));
      assertEquals ("/valid/hybrid_validate", m_sLastURI);

      assertArrayEquals (PDF, aClient.hybridValidateAsPdf (PDF, EPhormHybridCountry.DE));
      assertEquals ("/valid/hybrid_validate?country=DE", m_sLastURI);

      assertArrayEquals (PDF, aClient.hybridValidateAsPdf (PDF, "XX"));
      assertEquals ("/valid/hybrid_validate?country=XX", m_sLastURI);
    }
  }

  /**
   * An invalid document is answered with HTTP 400 and a regular PDF report, if the server side
   * "phorm.api.response.onfailure.http400" is enabled. That is not an error.
   *
   * @throws PhormClientException
   *         in case of an error
   */
  @Test
  public void testInvalidDocument () throws PhormClientException
  {
    try (final PhormClient aClient = _createClient ("/invalid"))
    {
      assertArrayEquals (PDF, aClient.determineAndValidateAsPdf (PAYLOAD));
    }
  }

  @Test
  public void testOldPhorm ()
  {
    _assertError ("/old", EPhormErrorType.RESPONSE_ERROR, "require phorm 2.3.0 or later");
  }

  @Test
  public void testEmptyBody ()
  {
    _assertError ("/empty", EPhormErrorType.RESPONSE_ERROR, "no PDF body");
  }

  @Test
  public void testServerError ()
  {
    _assertError ("/broken", EPhormErrorType.SERVICE_UNAVAILABLE, "boom");
  }
}
