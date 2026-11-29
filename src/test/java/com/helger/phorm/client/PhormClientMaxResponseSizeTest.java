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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.jspecify.annotations.NonNull;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.helger.base.io.nonblocking.NonBlockingByteArrayInputStream;
import com.helger.http.CHttp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Test class for the maximum response size of {@link PhormClient}.
 *
 * @author Philip Helger
 */
public final class PhormClientMaxResponseSizeTest
{
  private static final int MAX_SIZE = 1000;
  private static final ContentType CT_TEXT = ContentType.create ("text/plain", StandardCharsets.UTF_8);

  private HttpServer m_aServer;
  private volatile boolean m_bEndless;

  @NonNull
  private static byte [] _createBody (final int nSize)
  {
    final byte [] ret = new byte [nSize];
    Arrays.fill (ret, (byte) 'a');
    return ret;
  }

  @NonNull
  private static PhormRawResponse _handle (@NonNull final HttpEntity aEntity) throws IOException
  {
    final BasicClassicHttpResponse aResponse = new BasicClassicHttpResponse (CHttp.HTTP_OK);
    aResponse.setEntity (aEntity);
    return new PhormClient.PhormResponseHandler (new HttpGet ("http://localhost/"), MAX_SIZE).handleResponse (aResponse);
  }

  @NonNull
  private static HttpEntity _createEntity (final int nSize, final boolean bWithContentLength)
  {
    final byte [] aBody = _createBody (nSize);
    if (bWithContentLength)
      return new ByteArrayEntity (aBody, CT_TEXT);
    // Unknown length, like a chunked response
    return new InputStreamEntity (new NonBlockingByteArrayInputStream (aBody), -1, CT_TEXT);
  }

  private static void _assertTooLarge (@NonNull final HttpEntity aEntity) throws IOException
  {
    try
    {
      _handle (aEntity);
      fail ("Expected a ResponseTooLargeException");
    }
    catch (final PhormClient.ResponseTooLargeException ex)
    {
      assertEquals (CHttp.HTTP_OK, ex.getStatusCode ());
    }
  }

  @Test
  public void testHandlerBelowAndAtLimit () throws IOException
  {
    for (final boolean bWithContentLength : new boolean [] { true, false })
    {
      for (final int nSize : new int [] { 0, 1, MAX_SIZE - 1, MAX_SIZE })
      {
        final PhormRawResponse aResponse = _handle (_createEntity (nSize, bWithContentLength));
        assertEquals (CHttp.HTTP_OK, aResponse.getStatusCode ());
        assertArrayEquals (_createBody (nSize), aResponse.getBody ());
      }
    }
  }

  @Test
  public void testHandlerAboveLimit () throws IOException
  {
    for (final boolean bWithContentLength : new boolean [] { true, false })
    {
      _assertTooLarge (_createEntity (MAX_SIZE + 1, bWithContentLength));
      _assertTooLarge (_createEntity (10 * MAX_SIZE, bWithContentLength));
    }
  }

  @Test
  public void testHandlerWithoutContent () throws IOException
  {
    final BasicClassicHttpResponse aResponse = new BasicClassicHttpResponse (CHttp.HTTP_NO_CONTENT);
    final PhormRawResponse aRaw = new PhormClient.PhormResponseHandler (new HttpGet ("http://localhost/"), MAX_SIZE).handleResponse (aResponse);
    assertEquals (CHttp.HTTP_NO_CONTENT, aRaw.getStatusCode ());
    assertNull (aRaw.directGetBody ());
  }

  @Test
  public void testInvalidMaxResponseSize ()
  {
    try
    {
      PhormClient.builder ().baseURL ("http://localhost:8080").maxResponseSize (0).build ();
      fail ("Expected an IllegalStateException");
    }
    catch (final IllegalStateException ex)
    {
      // Expected
    }
  }

  private static void _sendBody (@NonNull final HttpExchange aExchange, final int nSize) throws IOException
  {
    final byte [] aBody = "2.3".getBytes (StandardCharsets.UTF_8);
    final byte [] aPadded = Arrays.copyOf (aBody, Math.max (nSize, aBody.length));
    Arrays.fill (aPadded, aBody.length, aPadded.length, (byte) ' ');
    aExchange.getResponseHeaders ().add ("Content-Type", "text/plain;charset=UTF-8");
    aExchange.sendResponseHeaders (CHttp.HTTP_OK, aPadded.length);
    try (final OutputStream aOS = aExchange.getResponseBody ())
    {
      aOS.write (aPadded);
    }
  }

  private static void _sendEndless (@NonNull final HttpExchange aExchange, final long nContentLength)
  {
    // Write until the client closes the connection
    try
    {
      aExchange.getResponseHeaders ().add ("Content-Type", "text/plain;charset=UTF-8");
      aExchange.sendResponseHeaders (CHttp.HTTP_OK, nContentLength);
      final byte [] aChunk = _createBody (8192);
      try (final OutputStream aOS = aExchange.getResponseBody ())
      {
        while (true)
          aOS.write (aChunk);
      }
    }
    catch (final IOException ex)
    {
      // Expected - the client gave up
    }
    finally
    {
      aExchange.close ();
    }
  }

  @Before
  public void startServer () throws IOException
  {
    m_aServer = HttpServer.create (new InetSocketAddress (InetAddress.getLoopbackAddress (), 0), 0);
    // The API path selects the behaviour, e.g. "/at/get/version"
    m_aServer.createContext ("/at", x -> _sendBody (x, MAX_SIZE));
    m_aServer.createContext ("/above", x -> _sendBody (x, MAX_SIZE + 1));
    // 0 means chunked
    m_aServer.createContext ("/endless-chunked", x -> _sendEndless (x, 0));
    m_aServer.createContext ("/endless-announced", x -> _sendEndless (x, 1_000_000_000_000L));
    m_aServer.createContext ("/switch", x -> {
      if (m_bEndless)
        _sendEndless (x, 0);
      else
        _sendBody (x, 3);
    });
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
                      .maxResponseSize (MAX_SIZE)
                      .build ();
  }

  private void _assertTooLarge (@NonNull final String sAPIPath)
  {
    try (final PhormClient aClient = _createClient (sAPIPath))
    {
      aClient.getServerVersionAsText ();
      fail ("Expected a PhormClientException");
    }
    catch (final PhormClientException ex)
    {
      // phorm answered - this is not an unavailable service
      assertEquals (EPhormErrorType.RESPONSE_ERROR, ex.getErrorType ());
      assertEquals (CHttp.HTTP_OK, ex.getStatusCode ());
      assertTrue (ex.getMessage (), ex.getMessage ().contains ("maximum response size of " + MAX_SIZE + " bytes"));
    }
  }

  @Test
  public void testServerAtLimit () throws PhormClientException
  {
    try (final PhormClient aClient = _createClient ("/at"))
    {
      assertEquals (MAX_SIZE, aClient.getMaxResponseSize ());
      assertEquals ("2.3", aClient.getServerVersionAsText ());
    }
  }

  @Test
  public void testServerAboveLimit ()
  {
    _assertTooLarge ("/above");
  }

  /**
   * Without aborting the request, closing the response would read the endless body forever.
   */
  @Test (timeout = 30_000)
  public void testServerEndless ()
  {
    _assertTooLarge ("/endless-chunked");
    _assertTooLarge ("/endless-announced");
  }

  @Test (timeout = 30_000)
  public void testServerUsableAfterAbort () throws PhormClientException
  {
    try (final PhormClient aClient = _createClient ("/switch"))
    {
      m_bEndless = true;
      for (int i = 0; i < 3; ++i)
        try
        {
          aClient.getServerVersionAsText ();
          fail ("Expected a PhormClientException");
        }
        catch (final PhormClientException ex)
        {
          assertEquals (EPhormErrorType.RESPONSE_ERROR, ex.getErrorType ());
        }

      // The aborted connections must not affect the next request
      m_bEndless = false;
      assertEquals ("2.3", aClient.getServerVersionAsText ());
    }
  }
}
