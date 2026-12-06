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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.HttpClientResponseHandler;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.io.entity.EntityTemplate;
import org.apache.hc.core5.http.io.entity.InputStreamEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.helger.annotation.Nonempty;
import com.helger.annotation.style.ReturnsMutableCopy;
import com.helger.annotation.style.VisibleForTesting;
import com.helger.base.builder.IBuilder;
import com.helger.base.enforce.ValueEnforcer;
import com.helger.base.io.iface.IHasInputStream;
import com.helger.base.io.stream.StreamHelper;
import com.helger.base.string.StringHelper;
import com.helger.collection.commons.CommonsArrayList;
import com.helger.collection.commons.ICommonsList;
import com.helger.ddd.DocumentDetails;
import com.helger.ddd.DocumentDetailsJsonHelper;
import com.helger.diver.api.coord.DVRCoordinate;
import com.helger.http.CHttp;
import com.helger.http.CHttpHeader;
import com.helger.httpclient.HttpClientHelper;
import com.helger.httpclient.HttpClientManager;
import com.helger.httpclient.HttpClientSettings;
import com.helger.json.IJson;
import com.helger.json.IJsonArray;
import com.helger.json.IJsonObject;
import com.helger.mime.CMimeType;
import com.helger.mime.IMimeType;
import com.helger.peppolid.factory.IIdentifierFactory;
import com.helger.peppolid.factory.SimpleIdentifierFactory;
import com.helger.xml.microdom.IMicroDocument;

/**
 * Client for the phorm REST API. It covers the liveness and readiness APIs, the version API and all
 * five validation APIs phorm offers:
 * <ul>
 * <li><code>GET /ping</code> - {@link #isAlive()}</li>
 * <li><code>GET /ready</code> - {@link #isReady()}</li>
 * <li><code>GET /api/get/version</code> - {@link #getServerVersion()},
 * {@link #getServerVersionAsText()}</li>
 * <li><code>GET /api/get/vesids</code> - {@link #getAllVESIDs(boolean)}</li>
 * <li><code>POST /api/validate/{vesid}</code> - {@link #validate(DVRCoordinate, byte[])}</li>
 * <li><code>POST /api/determinedoctype</code> - {@link #determineDocumentDetails(byte[])}</li>
 * <li><code>POST /api/dd_and_validate</code> - {@link #determineAndValidate(byte[])}</li>
 * <li><code>POST /api/hybrid_validate</code> -
 * {@link #hybridValidate(byte[], EPhormHybridCountry)}</li>
 * </ul>
 * and the two admin APIs, which require the separate admin token - see
 * {@link Builder#adminToken(String)}:
 * <ul>
 * <li><code>GET /api/admin/repositories</code> - {@link #getAdminRepositories()}</li>
 * <li><code>POST /api/admin/repositories/reload</code> - {@link #reloadAdminRepositories()}</li>
 * </ul>
 * <p>
 * Internally JSON is always requested, because it is the most compact of the representations phorm
 * offers and the only one that can be converted into the phive and ddd object models. The
 * <code>...AsXML</code>, <code>...AsHtml</code> and <code>...AsPdf</code> variants exist for
 * callers that want to store, display or print the server rendered representation instead. The
 * <code>...AsPdf</code> variants require phorm 3.0.0 or later.
 * <p>
 * phorm 3.1.0 and later deliver the validation results in the phive result format 2.0. The results
 * of older phorm versions (format 1.0) can still be read.
 * <p>
 * Every method that returns a typed result takes the payload as a <code>byte []</code> or as an
 * {@link IHasInputStream}. The latter is streamed to phorm, so a large document is never held in
 * memory as a whole - use {@link com.helger.base.io.stream.HasInputStream} to build one from an
 * arbitrary {@link InputStream} supplier. The <code>...AsXML</code>, <code>...AsHtml</code> and
 * <code>...AsPdf</code> variants take a <code>byte []</code> only.
 * <p>
 * Create one with the {@link #builder()} and reuse it - it holds an HTTP connection pool:
 *
 * <pre>
 * try (final PhormClient aClient = PhormClient.builder ()
 *                                             .baseURL ("http://localhost:8080")
 *                                             .token ("phorm-dev-token")
 *                                             .build ())
 * {
 *   final PhormValidationResult aResult = aClient.determineAndValidate (aXmlBytes);
 *   if (!aResult.isSuccess ())
 *     aResult.getAllErrors ().forEach (x -&gt; System.out.println (x.getAsString (Locale.US)));
 * }
 * </pre>
 *
 * @author Philip Helger
 */
public class PhormClient implements AutoCloseable
{
  private static final Logger LOGGER = LoggerFactory.getLogger (PhormClient.class);
  /**
   * The characters a country code passed to the hybrid validation API may consist of. The value is
   * deliberately <b>not</b> checked against {@link EPhormHybridCountry}, so that a country added to
   * the phorm side hybrid rules later needs no new release of this library - only the URL safety is
   * enforced here.
   */
  private static final Pattern COUNTRY_PATTERN = Pattern.compile ("[0-9A-Za-z_-]{1,20}");

  private final String m_sBaseURL;
  private final String m_sAPIPath;
  private final String m_sToken;
  private final String m_sAdminToken;
  private final IIdentifierFactory m_aIdentifierFactory;
  private final long m_nMaxResponseSize;
  private final HttpClientManager m_aHCM;
  private final boolean m_bOwnsHCM;

  /**
   * Thrown by the {@link PhormResponseHandler} if a response body exceeds the maximum response
   * size. It is an {@link IOException}, because that is all a response handler may throw, and is
   * turned into a {@link PhormClientException} of type {@link EPhormErrorType#RESPONSE_ERROR}.
   *
   * @author Philip Helger
   */
  @VisibleForTesting
  static final class ResponseTooLargeException extends IOException
  {
    private final int m_nStatusCode;

    ResponseTooLargeException (final int nStatusCode, @NonNull final String sMessage)
    {
      super (sMessage);
      m_nStatusCode = nStatusCode;
    }

    int getStatusCode ()
    {
      return m_nStatusCode;
    }
  }

  /**
   * Response handler that never fails on the status code. phorm answers an invalid document with
   * HTTP 400 and a regular result body, so the decision whether a status is an error can only be
   * made once the content type is known.
   * <p>
   * The body is read up to the maximum response size only. A larger body - announced by the
   * <code>Content-Length</code> header or detected while reading - aborts the request, so that the
   * connection is discarded instead of the rest of the body being read to reuse it.
   *
   * @author Philip Helger
   */
  @VisibleForTesting
  static final class PhormResponseHandler implements HttpClientResponseHandler <PhormRawResponse>
  {
    private final HttpUriRequest m_aRequest;
    private final long m_nMaxResponseSize;

    PhormResponseHandler (@NonNull final HttpUriRequest aRequest, final long nMaxResponseSize)
    {
      ValueEnforcer.notNull (aRequest, "Request");
      ValueEnforcer.isGT0 (nMaxResponseSize, "MaxResponseSize");
      m_aRequest = aRequest;
      m_nMaxResponseSize = nMaxResponseSize;
    }

    @NonNull
    private ResponseTooLargeException _abort (final int nStatusCode, @NonNull final String sMessage)
    {
      // Closes the connection immediately - a graceful close would read the remaining body
      m_aRequest.abort ();
      return new ResponseTooLargeException (nStatusCode, sMessage);
    }

    @NonNull
    public PhormRawResponse handleResponse (@NonNull final ClassicHttpResponse aHttpResponse) throws IOException
    {
      final int nStatusCode = aHttpResponse.getCode ();
      final HttpEntity aEntity = aHttpResponse.getEntity ();
      if (aEntity == null)
        return PhormRawResponse.createNoContent (nStatusCode);

      Charset aCharset = StandardCharsets.UTF_8;
      try
      {
        final ContentType aContentType = HttpClientHelper.getContentTypeOrDefault (aEntity);
        aCharset = HttpClientHelper.getCharset (aContentType, StandardCharsets.UTF_8);
      }
      catch (final RuntimeException ex)
      {
        // Unparsable or unsupported charset - stick with UTF-8
        LOGGER.warn ("Failed to determine the charset of the phorm response - using UTF-8 instead. Technical details: " +
                     ex.getMessage () +
                     " -- " +
                     ex.getClass ().getName ());
      }

      // Early check without reading anything
      final long nContentLength = aEntity.getContentLength ();
      if (nContentLength > m_nMaxResponseSize)
        throw _abort (nStatusCode,
                      "The phorm response announces " +
                                   nContentLength +
                                   " bytes, which exceeds the maximum response size of " +
                                   m_nMaxResponseSize +
                                   " bytes");

      final byte [] aBody;
      try (final InputStream aIS = aEntity.getContent ())
      {
        if (aIS == null)
          aBody = null;
        else
        {
          // Read one byte more than allowed, to tell "exactly at the limit" from "above the limit".
          // A byte array cannot hold more than Integer.MAX_VALUE bytes anyway.
          final int nReadLimit = m_nMaxResponseSize >= Integer.MAX_VALUE ? Integer.MAX_VALUE
                                                                         : (int) m_nMaxResponseSize + 1;
          aBody = aIS.readNBytes (nReadLimit);
          if (aBody.length > m_nMaxResponseSize)
            throw _abort (nStatusCode,
                          "The phorm response exceeds the maximum response size of " + m_nMaxResponseSize + " bytes");
        }
      }
      return new PhormRawResponse (nStatusCode, aEntity.getContentType (), aCharset, aBody);
    }
  }

  /**
   * Constructor for a client with default HTTP settings, the default API path and the
   * {@link SimpleIdentifierFactory}.
   *
   * @param sBaseURL
   *        The base URL of the phorm instance, e.g. <code>http://localhost:8080</code>. A trailing
   *        slash is removed. May neither be <code>null</code> nor empty.
   * @param sToken
   *        The value of the <code>X-Token</code> HTTP header, matching the server side
   *        <code>phorm.api.requiredtoken</code>. May be <code>null</code> only if the target
   *        instance requires no token.
   */
  public PhormClient (@NonNull @Nonempty final String sBaseURL, @Nullable final String sToken)
  {
    this (sBaseURL,
          CPhormClient.DEFAULT_API_PATH,
          sToken,
          null,
          SimpleIdentifierFactory.INSTANCE,
          CPhormClient.DEFAULT_MAX_RESPONSE_SIZE,
          null,
          null);
  }

  /**
   * Constructor without an admin token. Prefer {@link #builder()}.
   *
   * @param sBaseURL
   *        The base URL of the phorm instance. May neither be <code>null</code> nor empty.
   * @param sAPIPath
   *        The path below which the APIs reside, usually {@link CPhormClient#DEFAULT_API_PATH}. May
   *        neither be <code>null</code> nor empty.
   * @param sToken
   *        The value of the <code>X-Token</code> HTTP header. May be <code>null</code>.
   * @param aIdentifierFactory
   *        The identifier factory used to parse the participant, document type and process
   *        identifiers of the determined document details. May not be <code>null</code>.
   * @param aHttpClientSettings
   *        The HTTP settings to create an own connection pool from. Ignored if
   *        <code>aHttpClientManager</code> is provided. May be <code>null</code>.
   * @param aHttpClientManager
   *        An externally managed connection pool. If provided, it is <b>not</b> closed by
   *        {@link #close()}. May be <code>null</code>.
   */
  @Deprecated (forRemoval = true, since = "1.1.0")
  protected PhormClient (@NonNull @Nonempty final String sBaseURL,
                         @NonNull @Nonempty final String sAPIPath,
                         @Nullable final String sToken,
                         @NonNull final IIdentifierFactory aIdentifierFactory,
                         @Nullable final HttpClientSettings aHttpClientSettings,
                         @Nullable final HttpClientManager aHttpClientManager)
  {
    this (sBaseURL,
          sAPIPath,
          sToken,
          null,
          aIdentifierFactory,
          CPhormClient.DEFAULT_MAX_RESPONSE_SIZE,
          aHttpClientSettings,
          aHttpClientManager);
  }

  /**
   * Full constructor. Prefer {@link #builder()}.
   *
   * @param sBaseURL
   *        The base URL of the phorm instance. May neither be <code>null</code> nor empty.
   * @param sAPIPath
   *        The path below which the APIs reside, usually {@link CPhormClient#DEFAULT_API_PATH}. May
   *        neither be <code>null</code> nor empty.
   * @param sToken
   *        The value of the <code>X-Token</code> HTTP header for the validation APIs. May be
   *        <code>null</code>.
   * @param sAdminToken
   *        The value of the <code>X-Token</code> HTTP header for the admin APIs, matching the
   *        server side <code>phorm.api.admin.token</code>. May be <code>null</code> if the admin
   *        APIs are not used.
   * @param aIdentifierFactory
   *        The identifier factory used to parse the participant, document type and process
   *        identifiers of the determined document details. May not be <code>null</code>.
   * @param nMaxResponseSize
   *        The maximum size of a response body in bytes, usually
   *        {@link CPhormClient#DEFAULT_MAX_RESPONSE_SIZE}. A larger response fails with a
   *        {@link PhormClientException} of type {@link EPhormErrorType#RESPONSE_ERROR}. Must be
   *        &gt; 0.
   * @param aHttpClientSettings
   *        The HTTP settings to create an own connection pool from. Ignored if
   *        <code>aHttpClientManager</code> is provided. May be <code>null</code>.
   * @param aHttpClientManager
   *        An externally managed connection pool. If provided, it is <b>not</b> closed by
   *        {@link #close()}. May be <code>null</code>.
   * @since 1.1.0
   */
  protected PhormClient (@NonNull @Nonempty final String sBaseURL,
                         @NonNull @Nonempty final String sAPIPath,
                         @Nullable final String sToken,
                         @Nullable final String sAdminToken,
                         @NonNull final IIdentifierFactory aIdentifierFactory,
                         final long nMaxResponseSize,
                         @Nullable final HttpClientSettings aHttpClientSettings,
                         @Nullable final HttpClientManager aHttpClientManager)
  {
    ValueEnforcer.notEmpty (sBaseURL, "BaseURL");
    ValueEnforcer.notEmpty (sAPIPath, "APIPath");
    ValueEnforcer.notNull (aIdentifierFactory, "IdentifierFactory");
    ValueEnforcer.isGT0 (nMaxResponseSize, "MaxResponseSize");

    m_sBaseURL = StringHelper.trimEnd (sBaseURL, "/");
    m_sAPIPath = sAPIPath;
    m_sToken = sToken;
    m_sAdminToken = sAdminToken;
    m_aIdentifierFactory = aIdentifierFactory;
    m_nMaxResponseSize = nMaxResponseSize;
    if (aHttpClientManager != null)
    {
      m_aHCM = aHttpClientManager;
      m_bOwnsHCM = false;
      if (aHttpClientSettings != null)
        LOGGER.warn ("Passing HttpClientManager and HttpClientSettings - only the HttpClientManager is used");
    }
    else
    {
      m_aHCM = HttpClientManager.create (aHttpClientSettings != null ? aHttpClientSettings : new HttpClientSettings ());
      m_bOwnsHCM = true;
    }
  }

  @NonNull
  @Nonempty
  private String _buildURL (@NonNull @Nonempty final String sPath, @Nullable final String sQuery)
  {
    final String sURL = m_sBaseURL + m_sAPIPath + sPath;
    return StringHelper.isEmpty (sQuery) ? sURL : sURL + "?" + sQuery;
  }

  @NonNull
  private PhormRawResponse _execute (@NonNull final HttpUriRequest aRequest,
                                     @NonNull final EPhormResponseFormat eFormat,
                                     @Nullable final String sToken) throws PhormClientException
  {
    aRequest.addHeader (CHttpHeader.ACCEPT, eFormat.getMimeType ().getAsString ());
    if (StringHelper.isNotEmpty (sToken))
      aRequest.addHeader (CPhormClient.HEADER_X_TOKEN, sToken);

    try
    {
      return m_aHCM.execute (aRequest, new PhormResponseHandler (aRequest, m_nMaxResponseSize));
    }
    catch (final ResponseTooLargeException ex)
    {
      // phorm answered, but the body is not available
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      ex.getMessage (),
                                      PhormRawResponse.createNoContent (ex.getStatusCode ()));
    }
    catch (final IOException ex)
    {
      throw new PhormClientException (EPhormErrorType.SERVICE_UNAVAILABLE,
                                      "Failed to invoke the phorm API at '" + m_sBaseURL + "'",
                                      ex);
    }
  }

  @NonNull
  private PhormRawResponse _get (@NonNull @Nonempty final String sPath,
                                 @Nullable final String sQuery,
                                 @NonNull final EPhormResponseFormat eFormat) throws PhormClientException
  {
    final String sURL = _buildURL (sPath, sQuery);
    if (LOGGER.isDebugEnabled ())
      LOGGER.debug ("Invoking phorm API 'GET " + sURL + "'");
    return _execute (new HttpGet (sURL), eFormat, m_sToken);
  }

  @NonNull
  private PhormRawResponse _post (@NonNull @Nonempty final String sPath,
                                  @Nullable final String sQuery,
                                  @NonNull final HttpEntity aEntity,
                                  @NonNull final EPhormResponseFormat eFormat) throws PhormClientException
  {
    final String sURL = _buildURL (sPath, sQuery);
    if (LOGGER.isDebugEnabled ())
    {
      final long nContentLength = aEntity.getContentLength ();
      LOGGER.debug ("Invoking phorm API 'POST " +
                    sURL +
                    "' with " +
                    (nContentLength < 0 ? "a streamed payload" : nContentLength + " bytes"));
    }

    final HttpPost aPost = new HttpPost (sURL);
    aPost.setEntity (aEntity);
    return _execute (aPost, eFormat, m_sToken);
  }

  /**
   * Create the HTTP entity for a payload that is already in memory.
   *
   * @param aPayload
   *        The payload bytes. May not be <code>null</code>.
   * @param aContentType
   *        The content type to be sent. May not be <code>null</code>.
   * @return Never <code>null</code>.
   */
  @NonNull
  private static HttpEntity _createEntity (final byte @NonNull [] aPayload, @NonNull final IMimeType aContentType)
  {
    ValueEnforcer.notNull (aPayload, "Payload");
    return new ByteArrayEntity (aPayload, ContentType.create (aContentType.getAsString ()));
  }

  /**
   * Create the HTTP entity for a payload that is delivered as a stream, so that a large document
   * never has to be held in memory as a whole. A payload that can be read more than once - see
   * {@link IHasInputStream#isReadMultiple()} - yields a repeatable entity, so that the HTTP client
   * may replay the request; a payload that can be read only once yields a plain streaming entity.
   *
   * @param aPayload
   *        The payload provider. May not be <code>null</code>.
   * @param aContentType
   *        The content type to be sent. May not be <code>null</code>.
   * @return Never <code>null</code>.
   * @throws PhormClientException
   *         If the {@link InputStream} of a read-once payload cannot be opened.
   */
  @VisibleForTesting
  @NonNull
  static HttpEntity createStreamingEntity (@NonNull final IHasInputStream aPayload,
                                           @NonNull final IMimeType aContentType) throws PhormClientException
  {
    ValueEnforcer.notNull (aPayload, "Payload");
    final ContentType aCT = ContentType.create (aContentType.getAsString ());

    // A payload that can be read more than once delivers a new InputStream for every write, so
    // the entity may be replayed by the HTTP client
    if (aPayload.isReadMultiple ())
      return new EntityTemplate (aCT, aOS -> {
        try (final InputStream aIS = aPayload.getInputStream ())
        {
          if (aIS == null)
            throw new IOException ("Failed to open the InputStream of the payload " + aPayload);
          aIS.transferTo (aOS);
        }
      });

    // Only a single read is possible, so the stream must be opened up front
    final InputStream aIS = aPayload.getInputStream ();
    if (aIS == null)
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR,
                                      "Failed to open the InputStream of the payload " + aPayload);
    return new InputStreamEntity (aIS, aCT);
  }

  /**
   * Classify an HTTP status code that did not deliver a usable result. A 4xx means phorm understood
   * the request and refused it - the payload, the VESID or the token is at fault and repeating the
   * identical call cannot help. A 5xx means phorm reported itself as broken. Anything else is an
   * answer this library does not know what to do with.
   *
   * @param nStatusCode
   *        The HTTP status code as received.
   * @return Never <code>null</code>.
   */
  @NonNull
  private static EPhormErrorType _getErrorType (final int nStatusCode)
  {
    if (nStatusCode >= CHttp.HTTP_INTERNAL_SERVER_ERROR)
      return EPhormErrorType.SERVICE_UNAVAILABLE;
    if (nStatusCode >= CHttp.HTTP_BAD_REQUEST)
      return EPhormErrorType.REQUEST_ERROR;
    return EPhormErrorType.RESPONSE_ERROR;
  }

  private static void _checkForError (@NonNull final PhormRawResponse aResponse,
                                      @Nullable final EPhormResponseFormat eExpectedFormat) throws PhormClientException
  {
    if (aResponse.isStatusSuccess ())
      return;

    // A content wise invalid document is answered with HTTP 400 and a regular result body, if the
    // server side "phorm.api.response.onfailure.http400" is enabled. That is not an error.
    if (aResponse.getStatusCode () == CHttp.HTTP_BAD_REQUEST &&
        eExpectedFormat != null &&
        aResponse.hasMimeType (eExpectedFormat.getMimeType ()))
      return;

    if (aResponse.getStatusCode () == CHttp.HTTP_FORBIDDEN)
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR,
                                      "phorm rejected the value of the '" +
                                                                     CPhormClient.HEADER_X_TOKEN +
                                                                     "' HTTP header",
                                      aResponse);

    final String sBody = aResponse.getBodyAsString ();
    final String sDetails;
    if (sBody == null)
      sDetails = "<no response body>";
    else
      sDetails = sBody.length () > 500 ? sBody.substring (0, 500) + "..." : sBody;
    throw new PhormClientException (_getErrorType (aResponse.getStatusCode ()),
                                    "phorm returned an unexpected response: " + sDetails,
                                    aResponse);
  }

  @NonNull
  private PhormValidationResult _postValidation (@NonNull @Nonempty final String sPath,
                                                 @Nullable final String sQuery,
                                                 @NonNull final HttpEntity aEntity) throws PhormClientException
  {
    final PhormRawResponse aResponse = _post (sPath, sQuery, aEntity, EPhormResponseFormat.JSON);
    _checkForError (aResponse, EPhormResponseFormat.JSON);
    return PhormValidationResult.createFromResponse (aResponse, m_aIdentifierFactory);
  }

  @NonNull
  private IMicroDocument _postAsXML (@NonNull @Nonempty final String sPath,
                                     @Nullable final String sQuery,
                                     @NonNull final HttpEntity aEntity) throws PhormClientException
  {
    final PhormRawResponse aResponse = _post (sPath, sQuery, aEntity, EPhormResponseFormat.XML);
    _checkForError (aResponse, EPhormResponseFormat.XML);

    final IMicroDocument ret = aResponse.getBodyAsMicroDocument ();
    if (ret == null)
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response could not be parsed as XML",
                                      aResponse);
    return ret;
  }

  @NonNull
  private String _postAsHtml (@NonNull @Nonempty final String sPath,
                              @Nullable final String sQuery,
                              @NonNull final HttpEntity aEntity) throws PhormClientException
  {
    final PhormRawResponse aResponse = _post (sPath, sQuery, aEntity, EPhormResponseFormat.HTML);
    _checkForError (aResponse, EPhormResponseFormat.HTML);

    final String ret = aResponse.getBodyAsString ();
    if (ret == null)
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response carries no HTML body",
                                      aResponse);
    return ret;
  }

  private byte @NonNull [] _postAsPdf (@NonNull @Nonempty final String sPath,
                                       @Nullable final String sQuery,
                                       @NonNull final HttpEntity aEntity) throws PhormClientException
  {
    final PhormRawResponse aResponse = _post (sPath, sQuery, aEntity, EPhormResponseFormat.PDF);
    _checkForError (aResponse, EPhormResponseFormat.PDF);

    // phorm before 3.0.0 does not know PDF and falls back to JSON
    if (!aResponse.hasMimeType (EPhormResponseFormat.PDF.getMimeType ()))
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "phorm did not answer with a PDF but with '" +
                                                                      aResponse.getContentType () +
                                                                      "' - PDF reports require phorm 3.0.0 or later",
                                      aResponse);

    // The body was read for this call only, so it does not need to be copied
    final byte [] ret = aResponse.directGetBody ();
    if (ret == null || ret.length == 0)
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response carries no PDF body",
                                      aResponse);
    return ret;
  }

  /**
   * Invoke the document type determination API with an already created request entity.
   *
   * @param aEntity
   *        The request entity. May not be <code>null</code>.
   * @return The determined document details, or <code>null</code> if phorm answered HTTP 204.
   * @throws PhormClientException
   *         On a transport problem, a rejected token or an unparsable payload.
   */
  @Nullable
  private DocumentDetails _determineDocumentDetails (@NonNull final HttpEntity aEntity) throws PhormClientException
  {
    final PhormRawResponse aResponse = _post (CPhormClient.PATH_DETERMINE_DOCTYPE,
                                              null,
                                              aEntity,
                                              EPhormResponseFormat.JSON);
    _checkForError (aResponse, null);
    if (aResponse.getStatusCode () == CHttp.HTTP_NO_CONTENT)
      return null;

    return DocumentDetailsJsonHelper.getAsDocumentDetails (aResponse.getBodyAsJsonObjectOrThrow (),
                                                           m_aIdentifierFactory);
  }

  /**
   * Invoke an admin API with the admin token. The admin APIs check the <code>X-Token</code> HTTP
   * header against <code>phorm.api.admin.token</code> instead of
   * <code>phorm.api.requiredtoken</code>, and phorm rejects every admin request if no admin token
   * is configured on its side - so a call without an admin token is refused before anything is
   * sent.
   *
   * @param aRequest
   *        The request to be executed. May not be <code>null</code>.
   * @return The raw response. Never <code>null</code>.
   * @throws PhormClientException
   *         If no admin token is configured, or on a transport problem.
   */
  @NonNull
  private PhormRawResponse _executeAdmin (@NonNull final HttpUriRequest aRequest) throws PhormClientException
  {
    if (StringHelper.isEmpty (m_sAdminToken))
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR,
                                      "The phorm admin APIs require an admin token, but none is configured");

    if (LOGGER.isDebugEnabled ())
      LOGGER.debug ("Invoking phorm admin API '" + aRequest.getMethod () + " " + aRequest.getRequestUri () + "'");
    return _execute (aRequest, EPhormResponseFormat.JSON, m_sAdminToken);
  }

  /**
   * phorm registers the admin APIs only if <code>phorm.api.admin.token</code> is configured, so an
   * HTTP 404 means they are switched off rather than that something unexpected happened.
   *
   * @param aResponse
   *        The response to check. May not be <code>null</code>.
   * @throws PhormClientException
   *         If the response is an HTTP 404.
   */
  private static void _checkForAdminNotFound (@NonNull final PhormRawResponse aResponse) throws PhormClientException
  {
    if (aResponse.getStatusCode () == CHttp.HTTP_NOT_FOUND)
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR,
                                      "The phorm admin APIs are not available - they are only enabled if 'phorm.api.admin.token' is configured",
                                      aResponse);
  }

  /**
   * Build the <code>country</code> query parameter of the hybrid validation API. The value is
   * deliberately <b>not</b> checked against {@link EPhormHybridCountry}: a country that phorm
   * learns about after this library was released must be passable without a change in here, and
   * phorm falls back to its default for a country it does not know. Only the URL safety is
   * enforced.
   *
   * @param sCountryID
   *        The ID of the country. May be <code>null</code> or empty for none.
   * @return <code>null</code> if no country parameter is to be sent.
   * @throws PhormClientException
   *         If the country code is not a plain code.
   */
  @VisibleForTesting
  @Nullable
  static String getCountryQuery (@Nullable final String sCountryID) throws PhormClientException
  {
    if (StringHelper.isEmpty (sCountryID))
      return null;

    // The value ends up in the URL as-is, so anything that is not a plain code is refused
    if (!COUNTRY_PATTERN.matcher (sCountryID).matches ())
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR,
                                      "The country code '" + sCountryID + "' contains unsupported characters");
    return CPhormClient.QUERY_PARAM_COUNTRY + "=" + sCountryID;
  }

  @Nullable
  private static String _getCountryQuery (@Nullable final EPhormHybridCountry eCountry) throws PhormClientException
  {
    return eCountry == null ? null : getCountryQuery (eCountry.getID ());
  }

  /**
   * Interpret the response of the liveness API.
   *
   * @param aResponse
   *        The response to interpret. May not be <code>null</code>.
   * @return <code>true</code> for HTTP 200 with the plain text body <code>pong</code>.
   * @throws PhormClientException
   *         On any other response.
   */
  @VisibleForTesting
  static boolean getLiveness (@NonNull final PhormRawResponse aResponse) throws PhormClientException
  {
    _checkForError (aResponse, null);

    final String sBody = aResponse.getBodyAsString ();
    if (sBody == null || !CPhormClient.PING_RESPONSE.equals (sBody.trim ()))
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response of the liveness API is not '" +
                                                                      CPhormClient.PING_RESPONSE +
                                                                      "'",
                                      aResponse);
    return true;
  }

  /**
   * Interpret the response of the readiness API.
   *
   * @param aResponse
   *        The response to interpret. May not be <code>null</code>.
   * @return <code>true</code> for HTTP 200 with <code>{"ready":true}</code>, <code>false</code> for
   *         HTTP 503.
   * @throws PhormClientException
   *         On any other response.
   */
  @VisibleForTesting
  static boolean getReadiness (@NonNull final PhormRawResponse aResponse) throws PhormClientException
  {
    // Any HTTP 503 means "not ready" - also one from a proxy in front of phorm, which has no phorm
    // body
    if (aResponse.getStatusCode () == CHttp.HTTP_SERVICE_UNAVAILABLE)
      return false;
    _checkForError (aResponse, null);

    final IJsonObject aJson = aResponse.getBodyAsJsonObject ();
    if (aJson == null || !aJson.getAsBoolean (CPhormClient.JSON_READY, false))
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response of the readiness API carries no '\"" +
                                                                      CPhormClient.JSON_READY +
                                                                      "\":true'",
                                      aResponse);
    return true;
  }

  /**
   * @return The base URL of the phorm instance, without a trailing slash. Never <code>null</code>.
   */
  @NonNull
  @Nonempty
  public final String getBaseURL ()
  {
    return m_sBaseURL;
  }

  /**
   * @return The path below which the APIs reside. Never <code>null</code>.
   */
  @NonNull
  @Nonempty
  public final String getAPIPath ()
  {
    return m_sAPIPath;
  }

  /**
   * @return The identifier factory used to parse the identifiers of the determined document
   *         details. Never <code>null</code>.
   */
  @NonNull
  public final IIdentifierFactory getIdentifierFactory ()
  {
    return m_aIdentifierFactory;
  }

  /**
   * @return The maximum size of a response body in bytes. Always &gt; 0.
   * @since 1.1.0
   */
  public final long getMaxResponseSize ()
  {
    return m_nMaxResponseSize;
  }

  /**
   * Close the underlying HTTP connection pool, unless it was provided externally.
   */
  public void close ()
  {
    if (m_bOwnsHCM)
      StreamHelper.close (m_aHCM);
  }

  /**
   * Get the major and minor version of the target phorm instance, e.g. to check whether a feature
   * is available before using it. Calls <code>GET /api/get/version</code>.
   *
   * @return The version, or <code>null</code> if the phorm instance predates this API - it then
   *         answers HTTP 404.
   * @throws PhormClientException
   *         On a transport problem or an unexpected response.
   * @since 1.1.0
   */
  @Nullable
  public PhormServerVersion getServerVersion () throws PhormClientException
  {
    final PhormRawResponse aResponse = _get (CPhormClient.PATH_GET_VERSION, null, EPhormResponseFormat.JSON);
    if (aResponse.getStatusCode () == CHttp.HTTP_NOT_FOUND)
      return null;
    _checkForError (aResponse, null);

    final PhormServerVersion ret = PhormServerVersion.createFromJson (aResponse.getBodyAsJsonObjectOrThrow ());
    if (ret == null)
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response carries no valid major and minor version",
                                      aResponse);
    return ret;
  }

  /**
   * Get the major and minor version of the target phorm instance as plain text, e.g.
   * <code>2.3</code>. Calls <code>GET /api/get/version</code> with <code>Accept: text/plain</code>.
   * Prefer {@link #getServerVersion()} for comparisons.
   *
   * @return The version as <code>major.minor</code> without surrounding whitespace, or
   *         <code>null</code> if the phorm instance predates this API - it then answers HTTP 404.
   * @throws PhormClientException
   *         On a transport problem or an unexpected response, including a response that is not
   *         plain text.
   * @since 1.1.0
   */
  @Nullable
  public String getServerVersionAsText () throws PhormClientException
  {
    final PhormRawResponse aResponse = _get (CPhormClient.PATH_GET_VERSION, null, EPhormResponseFormat.TEXT);
    if (aResponse.getStatusCode () == CHttp.HTTP_NOT_FOUND)
      return null;
    _checkForError (aResponse, null);

    final String sBody = aResponse.getBodyAsString ();
    if (!aResponse.hasMimeType (EPhormResponseFormat.TEXT.getMimeType ()) || StringHelper.isBlank (sBody))
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response carries no plain text version",
                                      aResponse);
    return sBody.trim ();
  }

  /**
   * Check whether the target phorm instance is running, e.g. for a liveness check or as a
   * keep-alive. Calls <code>GET /ping</code> - in contrast to all other APIs this path is relative
   * to the base URL and not to the API path. No token is sent.
   * <p>
   * phorm always answers with the plain text <code>pong</code>, also while it is still loading its
   * validation rules - use {@link #isReady()} to check whether validation requests can be served.
   *
   * @return Always <code>true</code> - everything else is an exception.
   * @throws PhormClientException
   *         On a transport problem (phorm not reachable at all) or an unexpected response.
   * @since 1.1.0
   */
  public boolean isAlive () throws PhormClientException
  {
    final String sURL = m_sBaseURL + CPhormClient.PATH_PING;
    if (LOGGER.isDebugEnabled ())
      LOGGER.debug ("Invoking phorm API 'GET " + sURL + "'");
    return getLiveness (_execute (new HttpGet (sURL), EPhormResponseFormat.TEXT, null));
  }

  /**
   * Check whether the target phorm instance can currently serve validation requests, e.g. for a
   * readiness check. Calls <code>GET /ready</code> - in contrast to all other APIs this path is
   * relative to the base URL and not to the API path. No token is sent.
   * <p>
   * phorm answers HTTP 200 with <code>{"ready":true}</code> once all validation rules are loaded,
   * and HTTP 503 with <code>{"ready":false}</code> before that.
   *
   * @return <code>true</code> if phorm is ready, <code>false</code> if it is not (yet) - that is
   *         any HTTP 503.
   * @throws PhormClientException
   *         On a transport problem (phorm not reachable at all), on an unexpected response, or if
   *         the phorm instance does not offer the readiness API (phorm older than 2.2.18).
   * @since 1.1.0
   */
  public boolean isReady () throws PhormClientException
  {
    final String sURL = m_sBaseURL + CPhormClient.PATH_READY;
    if (LOGGER.isDebugEnabled ())
      LOGGER.debug ("Invoking phorm API 'GET " + sURL + "'");
    final PhormRawResponse aResponse = _execute (new HttpGet (sURL), EPhormResponseFormat.JSON, null);

    if (aResponse.getStatusCode () == CHttp.HTTP_NOT_FOUND)
    {
      // Use the version API to tell an old phorm from a wrong base URL
      final PhormServerVersion aVersion = getServerVersion ();
      final String sMsg;
      if (aVersion == null)
        sMsg = "The phorm instance at '" +
               m_sBaseURL +
               "' does not offer the readiness API '" +
               CPhormClient.PATH_READY +
               "' - it is older than phorm 2.2.18";
      else
        sMsg = "The phorm instance at '" +
               m_sBaseURL +
               "' with version " +
               aVersion.getAsString () +
               " answered HTTP 404 for the readiness API '" +
               CPhormClient.PATH_READY +
               "'";
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR, sMsg, aResponse);
    }
    return getReadiness (aResponse);
  }

  /**
   * Get all non-deprecated validation rule sets registered in the target phorm instance. Calls
   * <code>GET /api/get/vesids</code>.
   *
   * @return The list of rule sets, never <code>null</code>.
   * @throws PhormClientException
   *         On a transport problem or an unexpected response.
   */
  @NonNull
  @ReturnsMutableCopy
  public ICommonsList <PhormVESID> getAllVESIDs () throws PhormClientException
  {
    return getAllVESIDs (false);
  }

  /**
   * Get all validation rule sets registered in the target phorm instance. Calls
   * <code>GET /api/get/vesids</code>.
   *
   * @param bIncludeDeprecated
   *        <code>true</code> to also return deprecated rule sets.
   * @return The list of rule sets, never <code>null</code>.
   * @throws PhormClientException
   *         On a transport problem or an unexpected response.
   */
  @NonNull
  @ReturnsMutableCopy
  public ICommonsList <PhormVESID> getAllVESIDs (final boolean bIncludeDeprecated) throws PhormClientException
  {
    final String sQuery = bIncludeDeprecated ? CPhormClient.QUERY_PARAM_INCLUDE_DEPRECATED : null;
    final PhormRawResponse aResponse = _get (CPhormClient.PATH_GET_VESIDS, sQuery, EPhormResponseFormat.JSON);
    _checkForError (aResponse, EPhormResponseFormat.JSON);

    final ICommonsList <PhormVESID> ret = new CommonsArrayList <> ();
    final IJsonArray aArray = aResponse.getBodyAsJsonObjectOrThrow ().getAsArray (CPhormClient.JSON_VESIDS);
    if (aArray != null)
      for (final IJson aItem : aArray)
      {
        final PhormVESID aVESID = PhormVESID.createFromJson (aItem.getAsObject ());
        if (aVESID != null)
          ret.add (aVESID);
      }
    return ret;
  }

  /**
   * Validate an XML document against a specific validation rule set. Calls
   * <code>POST /api/validate/{vesid}</code>.
   *
   * @param aVESID
   *        The rule set to validate against. May not be <code>null</code>.
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The validation result. An invalid document is a regular result, not an exception.
   * @throws PhormClientException
   *         On a transport problem, a rejected token, an unparsable payload or an unresolvable
   *         VESID.
   */
  @NonNull
  public PhormValidationResult validate (@NonNull final DVRCoordinate aVESID,
                                         final byte @NonNull [] aPayload) throws PhormClientException
  {
    ValueEnforcer.notNull (aVESID, "VESID");
    return _postValidation (CPhormClient.PATH_VALIDATE + aVESID.getAsSingleID (),
                            null,
                            _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Validate an XML document against a specific validation rule set. Calls
   * <code>POST /api/validate/{vesid}</code>.
   *
   * @param sVESID
   *        The rule set to validate against, in its single string form, e.g.
   *        <code>eu.peppol.bis3:invoice:latest</code>. May neither be <code>null</code> nor empty.
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The validation result. An invalid document is a regular result, not an exception.
   * @throws PhormClientException
   *         If the VESID cannot be parsed, or on any of the problems listed at
   *         {@link #validate(DVRCoordinate, byte[])}.
   */
  @NonNull
  public PhormValidationResult validate (@NonNull @Nonempty final String sVESID,
                                         final byte @NonNull [] aPayload) throws PhormClientException
  {
    final DVRCoordinate aVESID = DVRCoordinate.parseOrNull (sVESID);
    if (aVESID == null)
      throw new PhormClientException (EPhormErrorType.REQUEST_ERROR, "The VESID '" + sVESID + "' could not be parsed");
    return validate (aVESID, aPayload);
  }

  /**
   * Validate an XML document against a specific validation rule set.
   *
   * @param aVESID
   *        The rule set to validate against. May not be <code>null</code>.
   * @param aPayload
   *        The provider of the XML document. It is streamed to phorm, so a large document is never
   *        held in memory as a whole. May not be <code>null</code>.
   * @return The validation result. An invalid document is a regular result, not an exception.
   * @throws PhormClientException
   *         If the payload cannot be opened, or on any of the problems listed at
   *         {@link #validate(DVRCoordinate, byte[])}.
   */
  @NonNull
  public PhormValidationResult validate (@NonNull final DVRCoordinate aVESID,
                                         @NonNull final IHasInputStream aPayload) throws PhormClientException
  {
    ValueEnforcer.notNull (aVESID, "VESID");
    return _postValidation (CPhormClient.PATH_VALIDATE + aVESID.getAsSingleID (),
                            null,
                            createStreamingEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Validate an XML document and get the server rendered XML representation of the result. Calls
   * <code>POST /api/validate/{vesid}</code> with <code>Accept: application/xml</code>.
   *
   * @param aVESID
   *        The rule set to validate against. May not be <code>null</code>.
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The <code>validationResults</code> XML document. Since phorm 3.1.0 it contains the
   *         phive result format 2.0 together with the previous elements, still without a
   *         namespace. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #validate(DVRCoordinate, byte[])}.
   */
  @NonNull
  public IMicroDocument validateAsXML (@NonNull final DVRCoordinate aVESID,
                                       final byte @NonNull [] aPayload) throws PhormClientException
  {
    ValueEnforcer.notNull (aVESID, "VESID");
    return _postAsXML (CPhormClient.PATH_VALIDATE + aVESID.getAsSingleID (),
                       null,
                       _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Validate an XML document and get the server rendered HTML report. Calls
   * <code>POST /api/validate/{vesid}</code> with <code>Accept: text/html</code>.
   *
   * @param aVESID
   *        The rule set to validate against. May not be <code>null</code>.
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The ready to render HTML report. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #validate(DVRCoordinate, byte[])}.
   */
  @NonNull
  public String validateAsHtml (@NonNull final DVRCoordinate aVESID,
                                final byte @NonNull [] aPayload) throws PhormClientException
  {
    ValueEnforcer.notNull (aVESID, "VESID");
    return _postAsHtml (CPhormClient.PATH_VALIDATE + aVESID.getAsSingleID (),
                        null,
                        _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Validate an XML document and get the server rendered PDF report. Calls
   * <code>POST /api/validate/{vesid}</code> with <code>Accept: application/pdf</code>. Requires
   * phorm 3.0.0 or later.
   *
   * @param aVESID
   *        The rule set to validate against. May not be <code>null</code>.
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The bytes of the ready to print PDF report. Never <code>null</code>.
   * @throws PhormClientException
   *         With {@link EPhormErrorType#RESPONSE_ERROR} if phorm does not answer with a PDF (older
   *         than 3.0.0), or on any of the problems listed at
   *         {@link #validate(DVRCoordinate, byte[])}.
   * @since 1.1.0
   */
  public byte @NonNull [] validateAsPdf (@NonNull final DVRCoordinate aVESID,
                                         final byte @NonNull [] aPayload) throws PhormClientException
  {
    ValueEnforcer.notNull (aVESID, "VESID");
    return _postAsPdf (CPhormClient.PATH_VALIDATE + aVESID.getAsSingleID (),
                       null,
                       _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the format and payload specifics of an XML document, without validating it. Calls
   * <code>POST /api/determinedoctype</code>.
   *
   * @param aPayload
   *        The XML document to be inspected. May not be <code>null</code>.
   * @return The determined document details, or <code>null</code> if phorm could not determine them
   *         - it answers that case with HTTP 204.
   * @throws PhormClientException
   *         On a transport problem, a rejected token or an unparsable payload.
   */
  @Nullable
  public DocumentDetails determineDocumentDetails (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return _determineDocumentDetails (_createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the format and payload specifics of an XML document, without validating it.
   *
   * @param aPayload
   *        The provider of the XML document. It is streamed to phorm, so a large document is never
   *        held in memory as a whole. May not be <code>null</code>.
   * @return The determined document details, or <code>null</code> if phorm could not determine
   *         them.
   * @throws PhormClientException
   *         If the payload cannot be opened, or on any of the problems listed at
   *         {@link #determineDocumentDetails(byte[])}.
   */
  @Nullable
  public DocumentDetails determineDocumentDetails (@NonNull final IHasInputStream aPayload) throws PhormClientException
  {
    return _determineDocumentDetails (createStreamingEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the document details and get the server rendered XML representation. Calls
   * <code>POST /api/determinedoctype</code> with <code>Accept: application/xml</code>.
   *
   * @param aPayload
   *        The XML document to be inspected. May not be <code>null</code>.
   * @return The <code>documentDetails</code> XML document, or <code>null</code> if phorm could not
   *         determine them.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #determineDocumentDetails(byte[])}.
   */
  @Nullable
  public IMicroDocument determineDocumentDetailsAsXML (final byte @NonNull [] aPayload) throws PhormClientException
  {
    final PhormRawResponse aResponse = _post (CPhormClient.PATH_DETERMINE_DOCTYPE,
                                              null,
                                              _createEntity (aPayload, CMimeType.APPLICATION_XML),
                                              EPhormResponseFormat.XML);
    _checkForError (aResponse, null);
    if (aResponse.getStatusCode () == CHttp.HTTP_NO_CONTENT)
      return null;

    final IMicroDocument ret = aResponse.getBodyAsMicroDocument ();
    if (ret == null)
      throw new PhormClientException (EPhormErrorType.RESPONSE_ERROR,
                                      "The phorm response could not be parsed as XML",
                                      aResponse);
    return ret;
  }

  /**
   * Determine the document type and validate against the matching rule set in one call, so the
   * caller does not need to know the VESID upfront. Calls <code>POST /api/dd_and_validate</code>.
   * <p>
   * An SBDH or XHE wrapped payload is unwrapped automatically, and a Peppol SBDH is validated as an
   * additional first layer of the result.
   *
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The validation result including the determined document details. An invalid document is
   *         a regular result, not an exception.
   * @throws PhormClientException
   *         On a transport problem, a rejected token, an unparsable payload or an undeterminable
   *         document type.
   */
  @NonNull
  public PhormValidationResult determineAndValidate (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return _postValidation (CPhormClient.PATH_DD_AND_VALIDATE,
                            null,
                            _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the document type and validate against the matching rule set in one call.
   *
   * @param aPayload
   *        The provider of the XML document. It is streamed to phorm, so a large document is never
   *        held in memory as a whole. May not be <code>null</code>.
   * @return The validation result including the determined document details.
   * @throws PhormClientException
   *         If the payload cannot be opened, or on any of the problems listed at
   *         {@link #determineAndValidate(byte[])}.
   */
  @NonNull
  public PhormValidationResult determineAndValidate (@NonNull final IHasInputStream aPayload) throws PhormClientException
  {
    return _postValidation (CPhormClient.PATH_DD_AND_VALIDATE,
                            null,
                            createStreamingEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the document type, validate, and get the server rendered XML representation. Calls
   * <code>POST /api/dd_and_validate</code> with <code>Accept: application/xml</code>.
   *
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The <code>validationResults</code> XML document. Since phorm 3.1.0 it contains the
   *         phive result format 2.0 together with the previous elements, still without a
   *         namespace. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #determineAndValidate(byte[])}.
   */
  @NonNull
  public IMicroDocument determineAndValidateAsXML (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return _postAsXML (CPhormClient.PATH_DD_AND_VALIDATE, null, _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the document type, validate, and get the server rendered HTML report. Calls
   * <code>POST /api/dd_and_validate</code> with <code>Accept: text/html</code>.
   *
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The ready to render HTML report. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #determineAndValidate(byte[])}.
   */
  @NonNull
  public String determineAndValidateAsHtml (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return _postAsHtml (CPhormClient.PATH_DD_AND_VALIDATE, null, _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Determine the document type, validate, and get the server rendered PDF report. Calls
   * <code>POST /api/dd_and_validate</code> with <code>Accept: application/pdf</code>. Requires
   * phorm 3.0.0 or later.
   *
   * @param aPayload
   *        The XML document to be validated. May not be <code>null</code>.
   * @return The bytes of the ready to print PDF report. Never <code>null</code>.
   * @throws PhormClientException
   *         With {@link EPhormErrorType#RESPONSE_ERROR} if phorm does not answer with a PDF (older
   *         than 3.0.0), or on any of the problems listed at {@link #determineAndValidate(byte[])}.
   * @since 1.1.0
   */
  public byte @NonNull [] determineAndValidateAsPdf (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return _postAsPdf (CPhormClient.PATH_DD_AND_VALIDATE, null, _createEntity (aPayload, CMimeType.APPLICATION_XML));
  }

  /**
   * Validate a ZUGFeRD / Factur-X hybrid PDF invoice with the phorm side default country rules.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @return The validation result, carrying the PDF carrier layers first.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public PhormValidationResult hybridValidate (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return hybridValidate (aPayload, (EPhormHybridCountry) null);
  }

  /**
   * Validate a ZUGFeRD / Factur-X hybrid PDF invoice. Calls <code>POST /api/hybrid_validate</code>.
   * The carrier side rules and the PDF/A-3 conformance are evaluated first, then the embedded XML
   * is extracted, its document type determined and its business rules applied. All layers are
   * returned in a single result.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param eCountry
   *        The country whose specific rules shall be applied. May be <code>null</code> to use the
   *        phorm side default.
   * @return The validation result, carrying the PDF carrier layers first. An invalid document is a
   *         regular result, not an exception.
   * @throws PhormClientException
   *         On a transport problem, a rejected token or an unusable PDF.
   */
  @NonNull
  public PhormValidationResult hybridValidate (final byte @NonNull [] aPayload,
                                               @Nullable final EPhormHybridCountry eCountry) throws PhormClientException
  {
    return _postValidation (CPhormClient.PATH_HYBRID_VALIDATE,
                            _getCountryQuery (eCountry),
                            _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a ZUGFeRD / Factur-X hybrid PDF invoice against the rules of an arbitrary country. Use
   * this instead of {@link #hybridValidate(byte[], EPhormHybridCountry)} if the country code comes
   * from the processed data rather than from a decision in the code - a country that phorm learns
   * about after this library was released is then passed on without a change in here. phorm falls
   * back to its default for a country it does not know.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param sCountryID
   *        The ID of the country whose specific rules shall be applied, e.g. <code>DE</code>. May
   *        be <code>null</code> or empty to use the phorm side default.
   * @return The validation result, carrying the PDF carrier layers first. An invalid document is a
   *         regular result, not an exception.
   * @throws PhormClientException
   *         If the country code is not a plain code, or on any of the problems listed at
   *         {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public PhormValidationResult hybridValidate (final byte @NonNull [] aPayload,
                                               @Nullable final String sCountryID) throws PhormClientException
  {
    return _postValidation (CPhormClient.PATH_HYBRID_VALIDATE,
                            getCountryQuery (sCountryID),
                            _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a ZUGFeRD / Factur-X hybrid PDF invoice with the phorm side default country rules.
   *
   * @param aPayload
   *        The provider of the PDF document. It is streamed to phorm, so a large document is never
   *        held in memory as a whole. May not be <code>null</code>.
   * @return The validation result, carrying the PDF carrier layers first.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public PhormValidationResult hybridValidate (@NonNull final IHasInputStream aPayload) throws PhormClientException
  {
    return hybridValidate (aPayload, (EPhormHybridCountry) null);
  }

  /**
   * Validate a ZUGFeRD / Factur-X hybrid PDF invoice.
   *
   * @param aPayload
   *        The provider of the PDF document. It is streamed to phorm, so a large document is never
   *        held in memory as a whole. May not be <code>null</code>.
   * @param eCountry
   *        The country whose specific rules shall be applied. May be <code>null</code>.
   * @return The validation result.
   * @throws PhormClientException
   *         If the payload cannot be opened, or on any of the problems listed at
   *         {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public PhormValidationResult hybridValidate (@NonNull final IHasInputStream aPayload,
                                               @Nullable final EPhormHybridCountry eCountry) throws PhormClientException
  {
    return _postValidation (CPhormClient.PATH_HYBRID_VALIDATE,
                            _getCountryQuery (eCountry),
                            createStreamingEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a ZUGFeRD / Factur-X hybrid PDF invoice against the rules of an arbitrary country.
   *
   * @param aPayload
   *        The provider of the PDF document. It is streamed to phorm, so a large document is never
   *        held in memory as a whole. May not be <code>null</code>.
   * @param sCountryID
   *        The ID of the country whose specific rules shall be applied. May be <code>null</code> or
   *        empty to use the phorm side default. See {@link #hybridValidate(byte[], String)} for why
   *        this exists.
   * @return The validation result.
   * @throws PhormClientException
   *         If the payload cannot be opened, if the country code is not a plain code, or on any of
   *         the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public PhormValidationResult hybridValidate (@NonNull final IHasInputStream aPayload,
                                               @Nullable final String sCountryID) throws PhormClientException
  {
    return _postValidation (CPhormClient.PATH_HYBRID_VALIDATE,
                            getCountryQuery (sCountryID),
                            createStreamingEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a hybrid PDF invoice with the phorm side default country rules and get the server
   * rendered XML representation.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @return The <code>validationResults</code> XML document. Since phorm 3.1.0 it contains the
   *         phive result format 2.0 together with the previous elements, still without a
   *         namespace. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public IMicroDocument hybridValidateAsXML (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return hybridValidateAsXML (aPayload, (EPhormHybridCountry) null);
  }

  /**
   * Validate a hybrid PDF invoice and get the server rendered XML representation. Calls
   * <code>POST /api/hybrid_validate</code> with <code>Accept: application/xml</code>.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param eCountry
   *        The country whose specific rules shall be applied. May be <code>null</code>.
   * @return The <code>validationResults</code> XML document. Since phorm 3.1.0 it contains the
   *         phive result format 2.0 together with the previous elements, still without a
   *         namespace. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public IMicroDocument hybridValidateAsXML (final byte @NonNull [] aPayload,
                                             @Nullable final EPhormHybridCountry eCountry) throws PhormClientException
  {
    return _postAsXML (CPhormClient.PATH_HYBRID_VALIDATE,
                       _getCountryQuery (eCountry),
                       _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a hybrid PDF invoice against the rules of an arbitrary country and get the server
   * rendered XML representation.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param sCountryID
   *        The ID of the country whose specific rules shall be applied. May be <code>null</code> or
   *        empty to use the phorm side default. See {@link #hybridValidate(byte[], String)} for why
   *        this exists.
   * @return The <code>validationResults</code> XML document. Since phorm 3.1.0 it contains the
   *         phive result format 2.0 together with the previous elements, still without a
   *         namespace. Never <code>null</code>.
   * @throws PhormClientException
   *         If the country code is not a plain code, or on any of the problems listed at
   *         {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public IMicroDocument hybridValidateAsXML (final byte @NonNull [] aPayload,
                                             @Nullable final String sCountryID) throws PhormClientException
  {
    return _postAsXML (CPhormClient.PATH_HYBRID_VALIDATE,
                       getCountryQuery (sCountryID),
                       _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a hybrid PDF invoice with the phorm side default country rules and get the server
   * rendered HTML report.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @return The ready to render HTML report. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public String hybridValidateAsHtml (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return hybridValidateAsHtml (aPayload, (EPhormHybridCountry) null);
  }

  /**
   * Validate a hybrid PDF invoice and get the server rendered HTML report. Calls
   * <code>POST /api/hybrid_validate</code> with <code>Accept: text/html</code>.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param eCountry
   *        The country whose specific rules shall be applied. May be <code>null</code>.
   * @return The ready to render HTML report. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public String hybridValidateAsHtml (final byte @NonNull [] aPayload,
                                      @Nullable final EPhormHybridCountry eCountry) throws PhormClientException
  {
    return _postAsHtml (CPhormClient.PATH_HYBRID_VALIDATE,
                        _getCountryQuery (eCountry),
                        _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a hybrid PDF invoice against the rules of an arbitrary country and get the server
   * rendered HTML report.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param sCountryID
   *        The ID of the country whose specific rules shall be applied. May be <code>null</code> or
   *        empty to use the phorm side default. See {@link #hybridValidate(byte[], String)} for why
   *        this exists.
   * @return The ready to render HTML report. Never <code>null</code>.
   * @throws PhormClientException
   *         If the country code is not a plain code, or on any of the problems listed at
   *         {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   */
  @NonNull
  public String hybridValidateAsHtml (final byte @NonNull [] aPayload,
                                      @Nullable final String sCountryID) throws PhormClientException
  {
    return _postAsHtml (CPhormClient.PATH_HYBRID_VALIDATE,
                        getCountryQuery (sCountryID),
                        _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a hybrid PDF invoice with the phorm side default country rules and get the server
   * rendered PDF report. Requires phorm 3.0.0 or later.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @return The bytes of the ready to print PDF report. Never <code>null</code>.
   * @throws PhormClientException
   *         On any of the problems listed at
   *         {@link #hybridValidateAsPdf(byte[], EPhormHybridCountry)}.
   * @since 1.1.0
   */
  public byte @NonNull [] hybridValidateAsPdf (final byte @NonNull [] aPayload) throws PhormClientException
  {
    return hybridValidateAsPdf (aPayload, (EPhormHybridCountry) null);
  }

  /**
   * Validate a hybrid PDF invoice and get the server rendered PDF report. Calls
   * <code>POST /api/hybrid_validate</code> with <code>Accept: application/pdf</code>. Requires
   * phorm 3.0.0 or later.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param eCountry
   *        The country whose specific rules shall be applied. May be <code>null</code>.
   * @return The bytes of the ready to print PDF report. Never <code>null</code>.
   * @throws PhormClientException
   *         With {@link EPhormErrorType#RESPONSE_ERROR} if phorm does not answer with a PDF (older
   *         than 3.0.0), or on any of the problems listed at
   *         {@link #hybridValidate(byte[], EPhormHybridCountry)}.
   * @since 1.1.0
   */
  public byte @NonNull [] hybridValidateAsPdf (final byte @NonNull [] aPayload,
                                               @Nullable final EPhormHybridCountry eCountry) throws PhormClientException
  {
    return _postAsPdf (CPhormClient.PATH_HYBRID_VALIDATE,
                       _getCountryQuery (eCountry),
                       _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Validate a hybrid PDF invoice against the rules of an arbitrary country and get the server
   * rendered PDF report. Requires phorm 3.0.0 or later.
   *
   * @param aPayload
   *        The PDF document to be validated. May not be <code>null</code>.
   * @param sCountryID
   *        The ID of the country whose specific rules shall be applied. May be <code>null</code> or
   *        empty to use the phorm side default. See {@link #hybridValidate(byte[], String)} for why
   *        this exists.
   * @return The bytes of the ready to print PDF report. Never <code>null</code>.
   * @throws PhormClientException
   *         If the country code is not a plain code, or on any of the problems listed at
   *         {@link #hybridValidateAsPdf(byte[], EPhormHybridCountry)}.
   * @since 1.1.0
   */
  public byte @NonNull [] hybridValidateAsPdf (final byte @NonNull [] aPayload,
                                               @Nullable final String sCountryID) throws PhormClientException
  {
    return _postAsPdf (CPhormClient.PATH_HYBRID_VALIDATE,
                       getCountryQuery (sCountryID),
                       _createEntity (aPayload, CMimeType.APPLICATION_PDF));
  }

  /**
   * Get the external repositories of the target phorm instance and the VES loaded from them. Calls
   * <code>GET /api/admin/repositories</code> with the admin token.
   *
   * @return The repository status. Never <code>null</code>.
   * @throws PhormClientException
   *         If no admin token is configured, if phorm has the admin APIs disabled, on a rejected
   *         admin token, on a transport problem or an unexpected response.
   * @see Builder#adminToken(String)
   * @since 1.1.0
   */
  @NonNull
  public PhormRepositoryStatus getAdminRepositories () throws PhormClientException
  {
    final PhormRawResponse aResponse = _executeAdmin (new HttpGet (_buildURL (CPhormClient.PATH_ADMIN_REPOSITORIES,
                                                                              null)));
    _checkForAdminNotFound (aResponse);
    _checkForError (aResponse, null);
    return PhormRepositoryStatus.createFromResponse (aResponse);
  }

  /**
   * Reload all external repositories of the target phorm instance from its configured repository
   * configuration file. Calls <code>POST /api/admin/repositories/reload</code> with the admin
   * token.
   * <p>
   * A failed reload is a regular result, not an exception: phorm then keeps the previously loaded
   * VES active, answers with HTTP 500, and {@link PhormRepositoryReloadResult#isSuccess()} is
   * <code>false</code> with the problems in {@link PhormRepositoryReloadResult#getErrors()}.
   *
   * @return The reload result. Never <code>null</code>.
   * @throws PhormClientException
   *         If no admin token is configured, if phorm has the admin APIs disabled, on a rejected
   *         admin token, on a transport problem or an unexpected response.
   * @see Builder#adminToken(String)
   * @since 1.1.0
   */
  @NonNull
  public PhormRepositoryReloadResult reloadAdminRepositories () throws PhormClientException
  {
    final PhormRawResponse aResponse = _executeAdmin (new HttpPost (_buildURL (CPhormClient.PATH_ADMIN_REPOSITORIES_RELOAD,
                                                                               null)));
    _checkForAdminNotFound (aResponse);

    // A failed reload is answered with HTTP 500 and a regular result body. Anything else at HTTP
    // 500 - e.g. an error page - is a broken service.
    final boolean bIsFailedReload = aResponse.getStatusCode () == CHttp.HTTP_INTERNAL_SERVER_ERROR &&
                                    aResponse.hasMimeType (EPhormResponseFormat.JSON.getMimeType ()) &&
                                    aResponse.getBodyAsJsonObject () != null;
    if (!bIsFailedReload)
      _checkForError (aResponse, null);
    return PhormRepositoryReloadResult.createFromResponse (aResponse);
  }

  /**
   * @return A new empty Builder. Never <code>null</code>.
   */
  @NonNull
  public static Builder builder ()
  {
    return new Builder ();
  }

  /**
   * Builder for {@link PhormClient}. The base URL is mandatory, everything else has a sensible
   * default.
   *
   * @author Philip Helger
   */
  public static class Builder implements IBuilder <PhormClient>
  {
    private String m_sBaseURL;
    private String m_sAPIPath = CPhormClient.DEFAULT_API_PATH;
    private String m_sToken;
    private String m_sAdminToken;
    private IIdentifierFactory m_aIdentifierFactory = SimpleIdentifierFactory.INSTANCE;
    private long m_nMaxResponseSize = CPhormClient.DEFAULT_MAX_RESPONSE_SIZE;
    private HttpClientSettings m_aHttpClientSettings;
    private HttpClientManager m_aHttpClientManager;

    /**
     * Builder constructor with all fields empty.
     */
    public Builder ()
    {}

    /**
     * @param s
     *        The base URL of the phorm instance, e.g. <code>http://localhost:8080</code>. A
     *        trailing slash is removed. Mandatory.
     * @return this for chaining
     */
    @NonNull
    public Builder baseURL (@Nullable final String s)
    {
      m_sBaseURL = s;
      return this;
    }

    /**
     * @param s
     *        The path below which the APIs reside. Defaults to
     *        {@link CPhormClient#DEFAULT_API_PATH}.
     * @return this for chaining
     */
    @NonNull
    public Builder apiPath (@Nullable final String s)
    {
      m_sAPIPath = s;
      return this;
    }

    /**
     * @param s
     *        The value of the <code>X-Token</code> HTTP header, matching the server side
     *        <code>phorm.api.requiredtoken</code>. Omit it only if the target instance requires no
     *        token.
     * @return this for chaining
     */
    @NonNull
    public Builder token (@Nullable final String s)
    {
      m_sToken = s;
      return this;
    }

    /**
     * @param s
     *        The value of the <code>X-Token</code> HTTP header for the admin APIs, matching the
     *        server side <code>phorm.api.admin.token</code>. It is a different value than
     *        {@link #token(String)} and is sent to the admin APIs only. Omit it if the admin APIs
     *        are not used - calling one of them then fails without contacting phorm.
     * @return this for chaining
     * @since 1.1.0
     */
    @NonNull
    public Builder adminToken (@Nullable final String s)
    {
      m_sAdminToken = s;
      return this;
    }

    /**
     * @param a
     *        The identifier factory used to parse the identifiers of the determined document
     *        details. Defaults to {@link SimpleIdentifierFactory}, which accepts any identifier.
     *        Use <code>PeppolIdentifierFactory</code> to have Peppol constraints enforced.
     * @return this for chaining
     */
    @NonNull
    public Builder identifierFactory (@Nullable final IIdentifierFactory a)
    {
      m_aIdentifierFactory = a;
      return this;
    }

    /**
     * @param n
     *        The maximum size of a response body in bytes. A larger response is not read into
     *        memory, but fails with a {@link PhormClientException} of type
     *        {@link EPhormErrorType#RESPONSE_ERROR}. Must be &gt; 0. Defaults to
     *        {@link CPhormClient#DEFAULT_MAX_RESPONSE_SIZE} (10 MB).
     * @return this for chaining
     * @since 1.1.0
     */
    @NonNull
    public Builder maxResponseSize (final long n)
    {
      m_nMaxResponseSize = n;
      return this;
    }

    /**
     * @param a
     *        The HTTP settings - timeouts, proxy, TLS - to create an own connection pool from.
     *        Ignored if an {@link HttpClientManager} is provided.
     * @return this for chaining
     */
    @NonNull
    public Builder httpClientSettings (@Nullable final HttpClientSettings a)
    {
      m_aHttpClientSettings = a;
      return this;
    }

    /**
     * @param a
     *        An externally managed connection pool. It is <b>not</b> closed by
     *        {@link PhormClient#close()}.
     * @return this for chaining
     */
    @NonNull
    public Builder httpClientManager (@Nullable final HttpClientManager a)
    {
      m_aHttpClientManager = a;
      return this;
    }

    @NonNull
    public PhormClient build ()
    {
      if (StringHelper.isEmpty (m_sBaseURL))
        throw new IllegalStateException ("The phorm base URL is required");
      if (StringHelper.isEmpty (m_sAPIPath))
        throw new IllegalStateException ("The phorm API path is required");
      if (m_aIdentifierFactory == null)
        throw new IllegalStateException ("The identifier factory is required");
      if (m_nMaxResponseSize <= 0)
        throw new IllegalStateException ("The maximum response size must be > 0");

      return new PhormClient (m_sBaseURL,
                              m_sAPIPath,
                              m_sToken,
                              m_sAdminToken,
                              m_aIdentifierFactory,
                              m_nMaxResponseSize,
                              m_aHttpClientSettings,
                              m_aHttpClientManager);
    }
  }
}
