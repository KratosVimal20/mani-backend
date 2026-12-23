/**
 * Lets the MANI API send email from your Gmail account (Render's free plan blocks SMTP).
 *
 * Setup:
 * 1. Open https://script.google.com, make a new project and paste this file over Code.gs.
 * 2. Project Settings (gear icon) > Script properties > add SECRET with a long random value.
 * 3. Deploy > New deployment > Web app. Execute as: Me. Who has access: Anyone. Allow the permission it asks for.
 * 4. Give the API the web app URL as MANI_MAIL_SCRIPT_URL and the same value as MANI_MAIL_SCRIPT_SECRET.
 */
function doPost(e) {
  var data = JSON.parse(e.postData.contents);
  var secret = PropertiesService.getScriptProperties().getProperty('SECRET');
  if (!secret || data.secret !== secret) return ContentService.createTextOutput('denied');
  MailApp.sendEmail({ to: data.to, subject: data.subject, htmlBody: data.html, name: 'MANI' });
  return ContentService.createTextOutput('ok');
}
