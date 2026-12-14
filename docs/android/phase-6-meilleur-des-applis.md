# Phase 6 — Le meilleur des autres applis (sans IA)

Version 0.6.0. Fonctions « essentielles » (E) et « utiles » (U) du tableau de la phase 0 qui
manquaient ou étaient partielles, toutes sans modèle d'IA.

| Fonction | Où | État |
|---|---|---|
| Alertes de zones brûlées / bouchées | Éditeur › Options d'affichage › « Zones brûlées et bouchées » | Fait : le moteur peint en rouge les hautes lumières écrêtées et en bleu les ombres bouchées (overlay `ClipWarnings`, valeurs sRGB comme l'histogramme). Le réglage est gardé. Pas pendant le recadrage. |
| Avant/après côte à côte | Éditeur › bouton « Avant/après » de la barre du haut | Fait : la photo d'origine, rendue une fois à la taille de la vue, à gauche d'une ligne que l'on fait glisser ; étiquettes « Avant » et « Après » ; suit le zoom et le déplacement. |
| Pile de retouches | Phase 2 | Déjà fait. |
| Traitement par lots | Galerie › sélection | Déjà fait (enregistrer la sélection, synchroniser les retouches, coller les réglages). |
| Fusion HDR | Galerie › sélection › « Fusion HDR » | Fait : `merge.hdr` (alignement, anti-fantôme moyen), nouvelle photo DNG ajoutée à la bibliothèque. Le moteur exige une série de bracketing (mêmes réglages sauf l'exposition). |
| Panorama | Galerie › sélection › « Panorama » | Fait : `merge.panorama`, nouvelle photo ajoutée. |
| Égaliser l'exposition | Galerie › sélection › « Égaliser l'exposition » | Fait : `develop.matchExposure` (la première photo choisie sert de référence ; vitesse × ISO ÷ ouverture²). |
| Recherche de poussières | Outils › Retouche › « Poussières » | Fait : `spot.findDust`, trois sensibilités ; chaque poussière trouvée reçoit une correction (une seule étape d'annulation ; ✕ annule tout). |
| Import de profils DCP | Profils › Importer | Déjà pris en charge par le moteur (`profile.import` accepte `.dcp`, `.cube` et les zip) ; rien à ajouter. |
| Édition HDR (écran HDR) | — | Évalué, non fait : l'aperçu HDR demande une surface d'affichage HDR (Android 14+ `Display.isHdr`, `ColorSpace.BT2020_HLG`) et un export Ultra HDR ; trop risqué sans le téléphone pour vérifier. À reprendre après les mesures. |
| Recherche de défauts de peau | — | Exclu : demande le détecteur de visages YuNet (modèle d'IA, voir ci-dessous). |

## Modèles d'IA possibles (à décider)

Aucun n'est ajouté. Tous fonctionneraient **hors ligne**, embarqués dans l'APK (pas de
téléchargement, pas d'autorisation INTERNET). Le moteur contient déjà **candle** (inférence en
Rust pur) : pas besoin d'ajouter ONNX Runtime pour la plupart. Les tailles sont celles des
poids, en ordre de grandeur (format float16 ou int8 quand c'est possible).

| Modèle | Licence | Taille ajoutée à l'APK | Utilité |
|---|---|---|---|
| YuNet (OpenCV Zoo, 2023) | MIT | ≈ 0,3 Mo | Détection de visages fiable (remplace le `FaceDetector` d'Android) ; active la recherche de défauts de peau déjà écrite dans le moteur (`spot.findBlemishes`). Meilleur rapport utilité/taille. |
| U²-Net-p | Apache-2.0 | ≈ 4,5 Mo | Masque « sujet » automatique (détourage grossier). |
| MODNet (portrait) | Apache-2.0 | ≈ 7 Mo (int8) à 25 Mo | Détourage précis des personnes (cheveux) : flou d'arrière-plan portrait, masque « personne ». |
| MobileSAM | Apache-2.0 | ≈ 40 Mo | Sélection d'objet en touchant la photo (masque par clic). |
| DeepLabV3-MobileNetV3 (ADE20K) | Apache-2.0 | ≈ 6 à 12 Mo | Masques « ciel », « végétation », « bâtiment », « personne » d'un coup. |
| Depth Anything V2 Small | Apache-2.0 | ≈ 25 Mo (int8) à 50 Mo (fp16) | Carte de profondeur : flou d'objectif réaliste selon la distance, masque de profondeur. |
| MI-GAN | MIT | ≈ 30 Mo | Suppression d'objets de bonne qualité (remplissage génératif léger, rapide sur téléphone). |
| LaMa (big-lama) | Apache-2.0 | ≈ 200 Mo | Suppression d'objets de qualité supérieure ; lourd (lent et volumineux). |
| NAFNet (SIDD, largeur 32) | MIT | ≈ 30 à 65 Mo | Débruitage IA des photos de nuit / hauts ISO. |
| SCUNet | Apache-2.0 | ≈ 35 à 70 Mo | Débruitage IA alternatif (bruit réel, plus lent). |
| Real-ESRGAN (realesr-general-x4v3) | BSD-3-Clause | ≈ 5 Mo | Agrandissement ×2/×4 (super-résolution) à l'export. |

Recommandation : **YuNet** d'abord (minuscule, débloque une fonction déjà écrite), puis
**MODNet** ou **U²-Net-p** pour le sujet, puis **MI-GAN** pour la suppression d'objets. Le
total de ces trois reste sous 40 Mo.

À noter : SAM 3, déjà prévu dans le moteur de bureau (`crates/segment`), n'est **pas** adapté :
licence SAM propre à Meta et poids de plusieurs gigaoctets.
