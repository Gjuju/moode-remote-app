/*
 * Translations of the local screens. English is the default; French is used when the device
 * language is French. Also loadable in Node (tests check that every language has the same keys).
 *
 * HTML: data-i18n="key" (text), data-i18n-placeholder="key", data-i18n-aria-label="key".
 * JS:   MoodeI18n.t('key', {name: 'value'})  ->  "{name}" placeholders are replaced.
 */
(function (root) {
  'use strict';

  var STRINGS = {
    en: {
      'list.close': 'Close',
      'list.hint': 'Tap an instance to connect to it. ★ = instance opened at startup.',
      'list.add': 'Add an instance',
      'list.connected': 'connected',
      'list.setPrimary': 'Set as primary instance',
      'list.moveUp': 'Move up',
      'list.moveDown': 'Move down',
      'list.edit': 'Edit',

      'form.titleNew': 'New instance',
      'form.titleEdit': 'Edit instance',
      'form.name': 'Name',
      'form.optional': '(optional)',
      'form.namePlaceholder': 'e.g. Living room',
      'form.url': 'Address',
      'form.primary': 'Primary instance (opened at startup)',
      'form.url2': 'Second address',
      'form.url2Hint': 'Same player on another network interface (e.g. Ethernet and Wi-Fi). Used when the other address does not answer.',
      'form.volumeStep': 'Volume step (volume keys)',
      'form.volumeStepError': 'The volume step must be a whole number from 1 to 10.',
      'form.sameAddresses': 'The two addresses are the same.',
      'form.save': 'Save',
      'form.cancel': 'Cancel',
      'form.delete': 'Delete this instance',
      'form.deleteConfirm': 'Delete “{name}”?',
      'form.duplicate': 'This address is already saved.',
      'form.saveFailed': 'Could not save: {error}',

      'url.error.empty': 'Enter the address of your moOde server.',
      'url.error.spaces': 'The address must not contain spaces.',
      'url.error.scheme': 'Only http:// and https:// addresses are accepted.',
      'url.error.invalid': 'Invalid address.',
      'url.error.host': 'Invalid host name or IP address.',
      'url.error.credentials': 'Credentials in the address are not supported.',

      'error.network.title': 'Unable to reach your moOde server',
      'error.network.text': 'Check your network connection and the configured address.',
      'error.timeout.text': 'The server does not respond. Check your network connection and the configured address.',
      'error.ssl.text': 'The server\'s HTTPS certificate is not trusted by this device. Install the moOde certificate on the device or use an http:// address.',
      'error.http.title': 'The moOde server returned an error',
      'error.http.text': 'The server is reachable but could not display the page (HTTP {status}).',
      'error.notmoode.title': 'This server is not a moOde server',
      'error.notmoode.text': 'The address responds, but it is not a moOde installation. Check the configured address.',
      'error.retry': 'Retry',
      'error.edit': 'Edit URL',
      'error.others': 'Other instances'
    },

    fr: {
      'list.close': 'Fermer',
      'list.hint': 'Touchez une instance pour vous y connecter. ★ = instance ouverte au démarrage.',
      'list.add': 'Ajouter une instance',
      'list.connected': 'connectée',
      'list.setPrimary': 'Définir comme instance principale',
      'list.moveUp': 'Monter',
      'list.moveDown': 'Descendre',
      'list.edit': 'Modifier',

      'form.titleNew': 'Nouvelle instance',
      'form.titleEdit': 'Modifier l\'instance',
      'form.name': 'Nom',
      'form.optional': '(facultatif)',
      'form.namePlaceholder': 'ex. Salon',
      'form.url': 'Adresse',
      'form.primary': 'Instance principale (ouverte au démarrage)',
      'form.url2': 'Seconde adresse',
      'form.url2Hint': 'Le même lecteur sur une autre interface réseau (ex. Ethernet et Wi-Fi). Utilisée quand l\'autre adresse ne répond pas.',
      'form.volumeStep': 'Pas de volume (touches de volume)',
      'form.volumeStepError': 'Le pas de volume doit être un nombre entier de 1 à 10.',
      'form.sameAddresses': 'Les deux adresses sont identiques.',
      'form.save': 'Enregistrer',
      'form.cancel': 'Annuler',
      'form.delete': 'Supprimer cette instance',
      'form.deleteConfirm': 'Supprimer « {name} » ?',
      'form.duplicate': 'Cette adresse est déjà enregistrée.',
      'form.saveFailed': 'Enregistrement impossible : {error}',

      'url.error.empty': 'Saisissez l\'adresse de votre serveur moOde.',
      'url.error.spaces': 'L\'adresse ne doit pas contenir d\'espace.',
      'url.error.scheme': 'Seules les adresses http:// et https:// sont acceptées.',
      'url.error.invalid': 'Adresse invalide.',
      'url.error.host': 'Nom d\'hôte ou adresse IP invalide.',
      'url.error.credentials': 'Les identifiants dans l\'adresse ne sont pas pris en charge.',

      'error.network.title': 'Impossible de joindre votre serveur moOde',
      'error.network.text': 'Vérifiez votre connexion réseau et l\'adresse configurée.',
      'error.timeout.text': 'Le serveur ne répond pas. Vérifiez votre connexion réseau et l\'adresse configurée.',
      'error.ssl.text': 'Le certificat HTTPS du serveur n\'est pas reconnu par cet appareil. Installez le certificat moOde sur l\'appareil ou utilisez une adresse http://.',
      'error.http.title': 'Le serveur moOde a renvoyé une erreur',
      'error.http.text': 'Le serveur est joignable mais n\'a pas pu afficher la page (HTTP {status}).',
      'error.notmoode.title': 'Ce serveur n\'est pas un serveur moOde',
      'error.notmoode.text': 'L\'adresse répond, mais ce n\'est pas une installation moOde. Vérifiez l\'adresse configurée.',
      'error.retry': 'Réessayer',
      'error.edit': 'Modifier l\'URL',
      'error.others': 'Autres instances'
    }
  };

  var DEFAULT_LANG = 'en';

  /** First supported language among the device's preferred languages, English otherwise. */
  function detectLanguage(languages) {
    for (var i = 0; i < languages.length; i++) {
      var code = String(languages[i] || '').toLowerCase().split('-')[0];
      if (STRINGS[code]) return code;
    }
    return DEFAULT_LANG;
  }

  var nav = root.navigator;
  var lang = detectLanguage(nav ? (nav.languages && nav.languages.length ? nav.languages : [nav.language]) : []);

  function t(key, params) {
    var text = STRINGS[lang][key];
    if (text === undefined) text = STRINGS[DEFAULT_LANG][key];
    if (text === undefined) return key;
    return text.replace(/\{(\w+)\}/g, function (match, name) {
      return params && params[name] !== undefined ? String(params[name]) : match;
    });
  }

  /** Translates the static markup of the page. */
  function apply(doc) {
    doc.documentElement.lang = lang;
    var nodes = doc.querySelectorAll('[data-i18n],[data-i18n-placeholder],[data-i18n-aria-label]');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (el.hasAttribute('data-i18n')) el.textContent = t(el.getAttribute('data-i18n'));
      if (el.hasAttribute('data-i18n-placeholder')) el.placeholder = t(el.getAttribute('data-i18n-placeholder'));
      if (el.hasAttribute('data-i18n-aria-label')) el.setAttribute('aria-label', t(el.getAttribute('data-i18n-aria-label')));
    }
  }

  var api = { t: t, apply: apply, lang: lang, detectLanguage: detectLanguage, STRINGS: STRINGS };
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.MoodeI18n = api;
})(this);
