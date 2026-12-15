# Phase 7 — Finition

Version 0.7.0, puis 1.0.0 sur la branche `release-finale`.

## Cohérence

- Textes : toutes les chaînes anglaises (`values`) ont leur traduction française
  (`values-fr`), pluriels compris (vérifié par script : aucune clé manquante ni en trop). Aucun
  texte anglais écrit en dur dans les écrans ajoutés (outils, comparaison, fusions). Le message
  d'échec d'une fusion est maintenant traduit.
- Libellés des outils : affichés par `FitText` (une ligne, taille réduite jusqu'à 8 sp puis « … ») :
  ils ne se chevauchent pas, même en français.
- Gestes : tous les outils à curseurs partagent les mêmes gestes (glisser vertical = paramètre,
  horizontal = valeur, appui maintenu = avant). Les outils à zones (flou d'objectif, vignette,
  visage, points) gardent leurs propres gestes. La ligne avant/après se déplace dans une bande de
  48 dp autour d'elle, sans gêner le zoom ni le déplacement ailleurs.
- Thème : l'éditeur est toujours sombre (jetons `Lc`) ; les nouvelles feuilles et puces
  utilisent les mêmes jetons.

## Performances (hôte x86 4 cœurs, processeur seul ; vue 1280 × 1900 comme le Pixel 9 Pro)

| Mesure | JPEG 12 Mpx | DNG 12 Mpx |
|---|---|---|
| Aperçu immédiat | 70 ms | 253 ms |
| Première vue complète (à froid) | 344 ms | 748 ms |
| Brouillon pendant un réglage (exposition / clarté / température) | 5 / 8 / 5 ms | 5 / 7 / 20 ms |
| Vue complète au relâchement | 66–100 ms | 130–155 ms |
| Export JPEG pleine taille | 826 ms | 2,1 s |
| Avant/après côte à côte (rendu « avant ») | 88 ms | 164 ms |

Étape créative (phases 4 et 5), vue complète avant → après optimisation (JPEG) :

| Effet | Avant | Après | Brouillon |
|---|---|---|---|
| Éclat | 133 ms | 109 ms | 21 ms |
| Contraste tonal | 129 ms | 90 ms | 16 ms |
| Drame | 147 ms | 99 ms | 18 ms |
| Effet HDR | 142 ms | 96 ms | 23 ms |
| Vintage | 123 ms | 59 ms | 13 ms |
| Rétro | 143 ms | 66 ms | 18 ms |
| Grunge | 208 ms | 85 ms | 21 ms |
| Cadres | 76 ms | 47 ms | 10 ms |
| Agrandir la toile | 82 ms | 55 ms | 14 ms |
| Flou d'objectif | 168 ms | 139 ms | 26 ms |

Optimisation faite : les conversions sRGB ↔ linéaire et les passes pixel par pixel de l'étape
créative tournent maintenant sur tous les cœurs (rayon), au lieu d'un seul.

À noter : l'étape créative tourne sur le processeur, pas sur le GPU. Pendant un glissement, le
brouillon reste entre 10 et 35 ms ici (30 à 100 images/s) ; sur le Pixel, les mesures envoyées
avec la version finale (Préférences › Afficher les temps de rendu, logcat `LightCraftPerf`)
diront si un effet passe sous 60 images/s.

## Autorisations de l'APK

`aapt2 dump badging` sur l'APK de release : `READ_MEDIA_IMAGES`,
`READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE` (jusqu'à Android 12) et
`DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (interne à androidx). **Aucune autorisation
INTERNET**, aucune bibliothèque Google Play Services, de publicité, d'analytics ou de suivi.

## Non vérifié

- Captures d'écran automatiques (Robolectric) : le dépôt Maven Central refusait le
  téléchargement (erreur 429) ; pas de contournement.
- Rendu et fluidité réels sur le Pixel 9 Pro (GPU Vulkan, 60 images/s), détection de visages
  d'Android, sélecteur de fichiers, icône (le secret n'est lu que par le workflow).

## Reprise après les étapes A, B et C (version finale 1.0.0)

### Cohérence

- Textes : contrôle refait par script après les ajouts (yeux rouges, imperfections, édition HDR,
  mesures par puce) : chaque clé anglaise a sa traduction française, pluriels compris.
- Gestes : les nouveaux outils suivent les mêmes règles que les autres : un toucher sur la photo
  pour agir à un endroit (yeux rouges), des puces pour les actions (Auto, sensibilités, Activé /
  Désactivé), les curseurs avec les gestes habituels ; la barre avant/après capte son glisser et le
  zoom n'en reçoit rien.
- Thème sombre : la vue GPU (étape A) peint le fond avec la couleur de toile du thème (`Lc.canvas`) :
  aucun éclair blanc ni bande noire à l'ouverture ou pendant la comparaison.

### Mesures finales (hôte x86 4 cœurs, sans GPU : chemin de repli du processeur)

| Mesure | JPEG 12,5 Mpx | DNG 12,5 Mpx |
|---|---|---|
| Ouverture : aperçu immédiat | 64 ms | 242 ms |
| Ouverture : première vue complète (à froid) | 315 ms | 736 ms |
| Réglage en direct, brouillon processeur (Exposition / Clarté / Température) | 4,8 / 8,3 / 4,8 ms | 5,1 / 7,4 / 23,5 ms |
| Vue complète au relâchement | 66 à 105 ms | 143 à 174 ms |
| Avant/après (rendu « avant ») | 99 ms | 162 ms |
| Export JPEG pleine taille | 0,91 s | 2,19 s |
| Yeux rouges automatiques (1 visage / 3 visages) | 76 / 143 ms | — |

Sur le téléphone, le brouillon passe par le GPU (étape A : jusqu'à 4 Mpx, présenté directement dans
la vue, une image par rafraîchissement de l'écran). Ces chiffres-là ne peuvent être mesurés que sur
le Pixel : Préférences › Afficher les temps de rendu (puce, images/s pendant le geste, temps par
étape).
