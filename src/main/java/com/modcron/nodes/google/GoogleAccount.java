// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.google;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.OAuth;
import com.modcron.node.ServiceType;
import java.util.List;

/**
 * The service type of a signed-in Google account. The owner registers their own OAuth client in
 * Google Cloud; the server runs the sign-in (authorisation code with PKCE, offline access, so it
 * holds a refresh token) and gives the nodes a current access token.
 */
@ServiceType(
    id = "google-account",
    name = "Google account",
    icon = "brand-google",
    description =
        "A Google account that the Google nodes sign in with. You register your own OAuth client"
            + " in Google Cloud (once), enter its client id and secret here, and press Sign in."
            + " 1. In console.cloud.google.com create a project and enable the APIs you use (Gmail,"
            + " Calendar, Drive, Sheets, People, Tasks). 2. APIs & Services > OAuth consent screen:"
            + " choose External, name the app, and add your own Google account as a test user."
            + " 3. Credentials > Create credentials > OAuth client ID > Web application, with the"
            + " redirect address this form shows as an authorised redirect URI. 4. Copy the client"
            + " id and secret into the fields below, then press Sign in. 5. Google shows 'Google"
            + " hasn't verified this app': it is your own app, so choose Advanced > Go to (app"
            + " name) and allow the access. In Testing status Google ends the sign-in after 7 days;"
            + " set the publishing status to In production (it stays unverified, which is fine for"
            + " one owner) to avoid that.")
@OAuth(
    authorizationUrl =
        "https://accounts.google.com/o/oauth2/v2/auth?access_type=offline&prompt=consent",
    tokenUrl = "https://oauth2.googleapis.com/token",
    scopes = {
      "https://www.googleapis.com/auth/gmail.modify",
      "https://www.googleapis.com/auth/calendar",
      "https://www.googleapis.com/auth/drive",
      "https://www.googleapis.com/auth/spreadsheets",
      "https://www.googleapis.com/auth/contacts",
      "https://www.googleapis.com/auth/tasks"
    },
    scopesField = "scopes",
    clientIdField = "clientId",
    clientSecretField = "clientSecret",
    pkce = true)
public record GoogleAccount(
    @Field(
            label = "Client id",
            kind = FieldKind.TEXT,
            required = true,
            help =
                "The client id of your OAuth client (Google Cloud > Credentials), such as"
                    + " 123-abc.apps.googleusercontent.com.")
        String clientId,
    @Field(
            label = "Client secret",
            kind = FieldKind.SECRET,
            required = true,
            help = "The client secret of the same OAuth client. Kept in the server's encrypted secrets file.")
        String clientSecret,
    @Field(
            label = "Scopes",
            kind = FieldKind.LIST,
            defaultValue =
                "[\"https://www.googleapis.com/auth/gmail.modify\","
                    + "\"https://www.googleapis.com/auth/calendar\","
                    + "\"https://www.googleapis.com/auth/drive\","
                    + "\"https://www.googleapis.com/auth/spreadsheets\","
                    + "\"https://www.googleapis.com/auth/contacts\","
                    + "\"https://www.googleapis.com/auth/tasks\"]",
            help =
                "What the sign-in asks Google for. The default covers every node in this plugin:"
                    + " Gmail (read, send, labels, drafts; not permanent delete, for that add"
                    + " https://mail.google.com/), Calendar, Drive, Sheets, Contacts and Tasks."
                    + " Remove the ones you do not need, or use narrower ones (for example"
                    + " gmail.readonly). Sign in again after changing them.")
        List<String> scopes) {}
