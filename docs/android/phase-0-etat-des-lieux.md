# LightCraft Android — Phase 0 : état des lieux

Version de référence : 0.0.7 (branche `feature/raw-develop-fr-0.0.7`). Inventaire établi en lisant
le code Kotlin (`apps/lightcraft-android/android`) et en interrogeant le moteur
(`MobileSession::commands()` : 388 commandes).

## 1. Inventaire

### 1a. Outils branchés dans l'appli

| Zone | Outils |
|---|---|
| Accueil | Onglet Galerie (photos du téléphone, filtre JPG/RAW, badge RAW, dossiers, sélection, import, suppression) ; onglet LightCraft (bibliothèque : vues, albums et dossiers, filtres, tri, recherche, grille justifiée ou carrée, regroupement par date, notes, marqueurs, corbeille) ; appareil photo ; import de fichiers |
| Éditeur › Actions | Auto, Redresser (Upright auto + recadrage contraint) |
| Éditeur › Préréglages | Préréglages intégrés et personnels, intensité 0–200 %, gestion, import |
| Éditeur › Recadrage | Formats (original, proportions, Instagram, TikTok), redressement, rotation, retournement, Géométrie (Upright auto/niveau/vertical/complet/guidé, transformations manuelles), recadrage contraint |
| Éditeur › Modifier | Auto ; Développer (RAW) ; Lumière + courbe (paramétrique, points, R, V, B) ; Couleur (balance des blancs, mode, pipette, vibrance, saturation, N&B, mélangeur TSL 8 teintes, étalonnage 3 voies + global) ; Effets (texture, clarté, voile, vignetage, grain) ; Détail (netteté, bruit, bruit de couleur) ; Optique (aberration chromatique, profil d'objectif) ; Profils (dont LUT .cube importées) |
| Éditeur › Masquage | Pinceau (taille, contour, débit, gomme), dégradé linéaire, dégradé radial, plage de couleurs, plage de luminance ; ajout/soustraction/inversion ; réglages locaux (lumière, couleur, effets, détail, optique) ; superposition du masque |
| Éditeur › Supprimer | Supprimer (remplissage PatchMatch, sans IA), Corriger, Cloner ; taille, contour, opacité |
| Éditeur, autres | Réglage ciblé (glisser sur la photo), avant (appui long), annuler/rétablir, versions, copier/coller les réglages, appliquer les réglages précédents, réinitialiser, histogramme et infos en surimpression, infos et note, diaporama |
| Export | JPG, TIF (8/16 bits, compression), AVIF, DNG, original ; taille ; qualité ; métadonnées (appareil, lieu) ; nom des fichiers ; netteté de sortie ; espace colorimétrique ; filigrane ; bordure ; partage |

### 1b. Présent dans le moteur Rust mais pas dans l'interface

| Fonction du moteur | Commandes | Utilisable hors ligne sur le téléphone ? |
|---|---|---|
| Yeux rouges / yeux d'animaux (pupille trouvée automatiquement dans l'ellipse, reflet) | `redeye.add`, `redeye.catchlight`, `redeye.delete` | Oui |
| Couleur ciblée (Point Color : prélever une couleur, décaler teinte/saturation/luminance) | `pointColor.pick`, `pointColor.delete` | Oui |
| Recherche automatique de poussières et d'imperfections | `spot.findDust`, `spot.findBlemishes` | Oui |
| Édition HDR (marge HDR, réglages SDR) | `develop.hdr`, curseurs `hdr.*` | Oui (affichage HDR à vérifier) |
| Fusion HDR et panorama | `merge.hdr`, `merge.panorama`, `merge.hdrPanorama` | Oui (plusieurs photos) |
| Mélange N&B automatique, égaliser l'exposition, synchroniser les réglages | `develop.autoBwMix`, `develop.matchExposure`, `develop.sync`, `develop.autoSync` | Oui |
| Préréglages de courbe, préréglages d'effets locaux | `curve.*Preset*`, `mask.*Effect*` | Oui |
| Activer/désactiver une section (œil) | `develop.sectionEnabled` | Oui |
| Comparaison avant/après (copier avant ↔ après, état « avant » personnalisé) | `beforeAfter.*` | Oui |
| Débruitage IA | `denoise.*` | Non tel quel : modèle ONNX téléchargé depuis Internet (interdit) ; possible s'il est embarqué dans l'APK |
| Masques IA : sujet, ciel, arrière-plan, personnes, objet, description | `segment.*`, `mask.objectPoint` | Non tel quel : modèle SAM 3 (plusieurs centaines de Mo) téléchargé |
| Détection et reconnaissance des visages | `faces.*` | Non tel quel : modèle téléchargé |
| Base d'objectifs Lensfun | `lens.downloadDatabase` | Non (téléchargement) ; les profils embarqués dans les fichiers fonctionnent |
| Planche contact, impression | `export.contactSheet`, `print.*` | Oui, peu utile sur téléphone |

### 1c. État des outils déjà demandés

| Outil | État | Détail |
|---|---|---|
| Yeux rouges | **Moteur seulement** | Rendu complet dans le moteur (CPU et GPU), mode animaux et reflet ; aucune interface. Pas de détection automatique des yeux (l'utilisateur pose l'ellipse). |
| Pinceau | **Présent (partiel)** | Masquage › Pinceau : taille, contour progressif, débit, gomme, superposition ; réglages locaux disponibles. Pas de « dureté » nommée (c'est le contour), pas de geste Snapseed. |
| Sélectif (points de contrôle) | **Absent** | Rien d'équivalent. Approchants : masque Plage de couleurs + Radial, et Point Color du moteur (non branché). |
| Visage (lissage peau, yeux, éclairage) | **Absent** | Le moteur sait seulement trouver des imperfections (`spot.findBlemishes`) ; sa détection de visages exige un modèle téléchargé. |
| Vignettage | **Présent (partiel)** | Effets › Vignetage : quantité, point médian, arrondi, contour, hautes lumières. Centre fixe, pas de luminosité intérieure séparée. |
| Flou d'objectif | **Absent** | Le moteur a une structure `lens_blur` dans ses réglages, mais le pipeline ne la rend pas. À écrire. |

## 2. Libellés qui se chevauchaient (corrigé dans cette version)

- Cause : dans la barre d'outils de l'éditeur, le libellé sous chaque icône était dessiné sans
  limite de largeur (`wrapContentWidth(unbounded = true)`), donc « Paramètres prédéfinis » ou
  « Corriger l'angle » passaient sur l'outil voisin.
- Correction : composant `FitText` (une ligne, taille réduite jusqu'à 8 sp, puis « … ») dans toutes
  les rangées d'outils ; cases de largeur égale (64 dp) dans la barre principale ; libellés courts
  dédiés (« Préréglages », « Redresser ») ; même correction pour le mode de l'outil Supprimer ; « … »
  sur les valeurs des champs d'export et les éléments de menu.
- Vocabulaire : « paramètre prédéfini » remplacé partout par « préréglage » (25 chaînes), ce qui
  raccourcit les titres, menus et boutons des écrans de préréglages.
- Vérification : largeur réelle de chaque libellé français mesurée avec la police Inter de l'appli,
  comparée à sa case. Les autres écrans (feuilles, menus, dialogues, export) placent leurs textes
  sur toute la largeur, sur plusieurs lignes ou dans des listes qui défilent.

## 3. Fonctionnalités des meilleures applis Android (à cocher)

Utilité : E = essentielle, U = utile, G = gadget. Difficulté : 1 (facile) à 5 (très difficile).
« Présent » : Oui / Partiel / Moteur (dans le moteur, pas dans l'interface) / Non.
Taille IA : estimation de ce qu'ajouterait à l'APK un modèle embarqué quantifié.

| ☐ | Fonction | Description | Meilleure appli | Utilité | Présent | Difficulté | Modèle IA (taille APK) |
|---|---|---|---|---|---|---|---|
| ☐ | Courbes RVB et par couche | Courbe de points sur la luminance et sur R, V, B | Lightroom | E | Oui | — | Non |
| ☐ | Mélangeur TSL | Teinte, saturation, luminance par plage de couleur | Lightroom | E | Oui | — | Non |
| ☐ | Étalonnage 3 voies | Teinte des ombres, tons moyens, hautes lumières | Lightroom | U | Oui | — | Non |
| ☐ | Profils d'appareil | Rendus par appareil (DCP), profils créatifs | Lightroom | U | Partiel (profils LightCraft + LUT) | 3 (import DCP) | Non |
| ☐ | Masque sujet | Sélection automatique du sujet principal | Lightroom | E | Moteur (modèle trop gros) | 4 | Oui, ~5–25 Mo (U²-Net-p / MODNet / MobileSAM int8) |
| ☐ | Masque ciel | Sélection automatique du ciel | Lightroom | E | Moteur (modèle trop gros) | 4 | Oui, ~3–10 Mo (segmentation ciel légère) |
| ☐ | Masque arrière-plan | Inverse du sujet | Lightroom | U | Moteur | 3 (si masque sujet) | Même modèle que sujet |
| ☐ | Masque personnes (peau, cheveux, vêtements) | Parties de personnes | Lightroom | U | Non | 5 | Oui, ~10–40 Mo (parsing humain) |
| ☐ | Réduction du bruit IA | Débruitage par réseau de neurones, surtout RAW | Lightroom | E (RAW) | Moteur (modèle téléchargé) | 4 | Oui, ~5–30 Mo |
| ☐ | Suppression d'objets hors ligne | Gommer un objet, remplissage | Google Photos | E | Oui (PatchMatch, sans IA) ; IA : Non | 4 (IA) | Option IA ~20–50 Mo (MI-GAN / LaMa int8) |
| ☐ | Redressement et perspective auto | Horizon et verticales automatiques | Lightroom | E | Oui (Upright) | — | Non |
| ☐ | Histogramme en direct | Histogramme mis à jour pendant les réglages | Lightroom | E | Oui | — | Non |
| ☐ | Alertes zones brûlées/bouchées | Écrêtage affiché en couleur sur la photo | Lightroom | U | Non | 2 | Non |
| ☐ | Avant/après côte à côte | Comparaison scindée ou côte à côte | Lightroom, Snapseed | U | Partiel (appui long) | 2 | Non |
| ☐ | Copier-coller des réglages | Vers une ou plusieurs photos | Lightroom | E | Oui | — | Non |
| ☐ | Versions d'une retouche | Plusieurs variantes nommées | Lightroom | U | Oui | — | Non |
| ☐ | Styles personnalisés à intensité réglable | Préréglages avec curseur d'intensité | Lightroom, VSCO | E | Oui | — | Non |
| ☐ | Import de LUT .cube | Rendus de couleur externes | Polarr | U | Oui | — | Non |
| ☐ | Traitement par lots | Appliquer / exporter sur une sélection | Lightroom, Snapseed | E | Partiel (coller sur sélection ; export unitaire) | 2 | Non |
| ☐ | Export avancé | Format, qualité, taille, EXIF/GPS conservés ou retirés | Lightroom | E | Oui | — | Non |
| ☐ | Pile de retouches modifiable | Liste des outils appliqués, rouvrir/masquer | Snapseed | E | Non | 3 | Non |
| ☐ | Pinceau de retouche localisée | Réglages peints au doigt | Snapseed | E | Oui (Masquage) | — | Non |
| ☐ | Points de contrôle (sélectif) | Ajustement local auto-délimité | Snapseed | U | Non | 3 | Non |
| ☐ | Correcteur / tampon | Corriger, cloner | Snapseed | E | Oui | — | Non |
| ☐ | Yeux rouges | Correction auto/manuelle | Photoshop Express | U | Moteur | 2 | Non (détection : `FaceDetector` d'Android) |
| ☐ | Retouche visage | Lissage peau, yeux, éclairage | Photoshop Express | U | Non | 4 | Optionnel (repères du visage ~3 Mo) |
| ☐ | Flou d'objectif (bokeh) | Zone nette, flou en disque | Snapseed | U | Non | 3 (sans profondeur) | Optionnel (profondeur ~10–30 Mo) |
| ☐ | Vignetage déplaçable | Centre, intérieur/extérieur | Snapseed | U | Partiel | 2 | Non |
| ☐ | Grain argentique, vintage, rétro | Effets de style | VSCO, Snapseed | U | Partiel (grain) | 2–3 | Non |
| ☐ | Glow, drame, HDR-look, grunge | Effets créatifs | Snapseed | G | Non | 2–3 | Non |
| ☐ | Double exposition | Fusion de deux photos | Snapseed | G | Non | 3 | Non |
| ☐ | Texte et cadres | Texte, bordures décoratives | Snapseed | G | Partiel (filigrane, bordure à l'export) | 2 | Non |
| ☐ | Agrandir la toile | Marges unies, floues ou remplies | Snapseed | G | Non | 2 (IA : 4) | Remplissage IA ~20–50 Mo |
| ☐ | Fusion HDR / panorama | Plusieurs prises en une | Lightroom | U | Moteur | 3 | Non |
| ☐ | Édition HDR (écran HDR) | Photos HDR pour écrans compatibles | Lightroom | U | Moteur | 3 | Non |
| ☐ | Recherche de poussières | Détecte les taches de capteur | Lightroom | U | Moteur | 1 | Non |
| ☐ | Égaliser l'exposition / synchro | Harmoniser une série | Lightroom | U | Moteur | 2 | Non |
| ☐ | Super résolution | Agrandir ×2 | Lightroom | G | Non | 4 | Oui ~5–20 Mo |
| ☐ | Recadrage intelligent | Proposer des cadrages | Polarr | G | Non | 4 | Oui ~5 Mo |
