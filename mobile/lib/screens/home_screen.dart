import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../core/theme/kola_icons.dart';
import 'package:provider/provider.dart';
import 'package:qr_flutter/qr_flutter.dart';

import '../core/theme/app_colors.dart';
import '../core/theme/app_spacing.dart';
import '../core/theme/app_typography.dart';
import '../core/utils/formatters.dart';
import '../core/widgets/confirm_operation.dart';
import '../core/widgets/kola_shell.dart';
import '../core/widgets/kola_ui.dart';
import '../core/widgets/transaction_tile.dart';
import '../providers/kola_data_provider.dart';
import '../routes/kola_route.dart';
import '../services/wallet_service.dart';
import '../core/utils/idempotency_key.dart';
import 'package:url_launcher/url_launcher.dart';

class _QuickAction {
  const _QuickAction(this.icon, this.title, this.route);
  final IconData icon;
  final String title;
  final KolaRoute route;
}

/// Raccourcis de l'accueil. Bankivi, Prêts et Planifié ont déjà leur onglet
/// dans la barre du bas : on ne les répète pas ici.
const _actions = <_QuickAction>[
  _QuickAction(
    KolaIcons.storefrontOutline,
    'Payer un marchand',
    KolaRoute.scan,
  ),
  _QuickAction(KolaIcons.receiptOutline, 'Factures', KolaRoute.bills),
  _QuickAction(KolaIcons.tvOutline, 'Abonnements', KolaRoute.subscriptions),
];

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key, required this.onNavigate});

  final void Function(KolaRoute) onNavigate;

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  bool _hidden = false;

  @override
  Widget build(BuildContext context) {
    final data = context.watch<KolaDataProvider>();
    final recent = data.recentTransactions();

    return KolaScreen(
      route: KolaRoute.home,
      onNavigate: widget.onNavigate,
      children: [
        _WelcomeRow(firstName: data.user?.firstName ?? 'Client'),
        const SizedBox(height: AppSpacing.md),
        _WalletCard(
          balance: data.balance,
          hidden: _hidden,
          onToggleHidden: () => setState(() => _hidden = !_hidden),
          onShowQr: _showQrSheet,
          onRecharge: _showRechargeSheet,
          onSend: () => widget.onNavigate(KolaRoute.scan),
        ),
        const SizedBox(height: AppSpacing.md),
        _ActionRow(onNavigate: widget.onNavigate),
        SectionTitle(
          'Activité récente',
          action: 'Tout voir',
          onAction: () => widget.onNavigate(KolaRoute.transactionHistory),
        ),
        KolaCard(
          padding: const EdgeInsets.symmetric(
            horizontal: AppSpacing.md,
            vertical: 4,
          ),
          child: recent.isEmpty
              ? EmptyState(
                  icon: data.loading
                      ? KolaIcons.hourglassOutline
                      : KolaIcons.receiptOutline,
                  title: data.loading
                      ? 'Chargement…'
                      : 'Aucune activité récente',
                  message: 'Vos prochaines transactions apparaîtront ici.',
                )
              : Column(
                  children: [
                    for (var i = 0; i < recent.length && i < 5; i++)
                      TransactionTile(
                        transaction: recent[i],
                        withDivider: i > 0,
                        showDay: true,
                        onTap: () =>
                            widget.onNavigate(KolaRoute.transactionHistory),
                      ),
                  ],
                ),
        ),
      ],
    );
  }

  void _showQrSheet() {
    final user = context.read<KolaDataProvider>().user;
    showDialog<void>(
      context: context,
      barrierColor: const Color(0x88002353),
      builder: (context) => _QrDialog(
        name: user?.fullName ?? 'Compte KOLA',
        phone: user?.phone ?? '+228',
      ),
    );
  }

  void _showRechargeSheet() {
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (sheetContext) =>
          _RechargeSheet(data: context.read<KolaDataProvider>()),
    );
  }
}

class _WelcomeRow extends StatelessWidget {
  const _WelcomeRow({required this.firstName});

  final String firstName;

  @override
  Widget build(BuildContext context) {
    return Text(
      'Bonjour, $firstName',
      style: AppTypography.body.copyWith(fontSize: 19),
    );
  }
}

class _WalletCard extends StatelessWidget {
  const _WalletCard({
    required this.balance,
    required this.hidden,
    required this.onToggleHidden,
    required this.onShowQr,
    required this.onRecharge,
    required this.onSend,
  });

  final double balance;
  final bool hidden;
  final VoidCallback onToggleHidden;
  final VoidCallback onShowQr;
  final VoidCallback onRecharge;
  final VoidCallback onSend;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(22),
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(AppRadius.lg),
        color: AppColors.primary,
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  'Solde du compte courant',
                  style: AppTypography.body.copyWith(
                    fontSize: 13,
                    color: const Color(0xFFE3E7F5),
                  ),
                ),
              ),
              GestureDetector(
                onTap: onShowQr,
                child: const Padding(
                  padding: EdgeInsets.symmetric(horizontal: 12),
                  child: Icon(
                    KolaIcons.qrCode,
                    size: 21,
                    color: AppColors.white,
                  ),
                ),
              ),
              GestureDetector(
                onTap: onToggleHidden,
                child: Icon(
                  hidden ? KolaIcons.eyeOffOutline : KolaIcons.eyeOutline,
                  size: 21,
                  color: AppColors.white,
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          RichText(
            text: TextSpan(
              style: AppTypography.balance,
              children: [
                TextSpan(text: hidden ? '••••••' : money(balance)),
                TextSpan(
                  text: ' FCFA',
                  style: AppTypography.balance.copyWith(fontSize: 24),
                ),
              ],
            ),
          ),
          const SizedBox(height: 22),
          Row(
            children: [
              Expanded(
                child: _WalletButton(
                  label: 'Recharger',
                  icon: KolaIcons.addCircleOutline,
                  background: AppColors.yellow,
                  foreground: AppColors.primary,
                  onTap: onRecharge,
                ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: _WalletButton(
                  label: 'Envoyer',
                  icon: KolaIcons.sendOutline,
                  background: AppColors.white.withValues(alpha: 0.13),
                  foreground: AppColors.white,
                  onTap: onSend,
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _WalletButton extends StatelessWidget {
  const _WalletButton({
    required this.label,
    required this.icon,
    required this.background,
    required this.foreground,
    required this.onTap,
  });

  final String label;
  final IconData icon;
  final Color background;
  final Color foreground;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      onTap: onTap,
      child: Container(
        height: 45,
        alignment: Alignment.center,
        decoration: BoxDecoration(
          color: background,
          borderRadius: BorderRadius.circular(24),
        ),
        child: Row(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Icon(icon, size: 18, color: foreground),
            const SizedBox(width: 8),
            Text(
              label,
              style: AppTypography.button.copyWith(
                fontSize: 13,
                color: foreground,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _ActionRow extends StatelessWidget {
  const _ActionRow({required this.onNavigate});

  final void Function(KolaRoute) onNavigate;

  @override
  Widget build(BuildContext context) {
    return Row(
      children: [
        for (var i = 0; i < _actions.length; i++) ...[
          if (i > 0) const SizedBox(width: 10),
          Expanded(
            child: GestureDetector(
              onTap: () => onNavigate(_actions[i].route),
              child: Container(
                padding: const EdgeInsets.symmetric(vertical: 14),
                decoration: BoxDecoration(
                  color: AppColors.white,
                  borderRadius: BorderRadius.circular(15),
                  border: Border.all(color: AppColors.hairline),
                ),
                child: Column(
                  children: [
                    IconCircle(_actions[i].icon),
                    const SizedBox(height: 8),
                    Text(
                      _actions[i].title,
                      textAlign: TextAlign.center,
                      style: AppTypography.caption.copyWith(
                        color: AppColors.ink,
                        fontWeight: FontWeight.w700,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ],
      ],
    );
  }
}

class _QrDialog extends StatelessWidget {
  const _QrDialog({required this.name, required this.phone});

  final String name;
  final String phone;

  @override
  Widget build(BuildContext context) {
    return Dialog(
      insetPadding: const EdgeInsets.all(22),
      backgroundColor: AppColors.white,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(25)),
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Row(
              mainAxisAlignment: MainAxisAlignment.end,
              children: [
                GestureDetector(
                  onTap: () => Navigator.of(context).pop(),
                  child: const Icon(KolaIcons.close, size: 24),
                ),
              ],
            ),
            Row(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                const KolaLogo(size: 38),
                const SizedBox(width: 8),
                Text(
                  'KOLA',
                  style: AppTypography.screenTitle.copyWith(
                    fontSize: 18,
                    color: AppColors.primary,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 18),
            Text('Recevoir de l’argent', style: AppTypography.screenTitle),
            const SizedBox(height: 6),
            Text(
              'Faites scanner ce QR par la personne qui souhaite vous envoyer de l’argent.',
              textAlign: TextAlign.center,
              style: AppTypography.caption.copyWith(fontSize: 10),
            ),
            const SizedBox(height: 18),
            Container(
              width: 247,
              height: 247,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                borderRadius: BorderRadius.circular(18),
                border: Border.all(color: AppColors.border),
              ),
              child: QrImageView(
                data: '{"type":"KOLA_P2P","phone":"$phone"}',
                size: 215,
                eyeStyle: const QrEyeStyle(
                  eyeShape: QrEyeShape.square,
                  color: AppColors.primary,
                ),
                dataModuleStyle: const QrDataModuleStyle(
                  dataModuleShape: QrDataModuleShape.square,
                  color: AppColors.primary,
                ),
              ),
            ),
            const SizedBox(height: 14),
            Text(name, style: AppTypography.screenTitle.copyWith(fontSize: 16)),
            const SizedBox(height: 3),
            Text(phone, style: AppTypography.smallBold.copyWith(fontSize: 12)),
            const SizedBox(height: 16),
            Container(
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: AppColors.greenPale,
                borderRadius: BorderRadius.circular(12),
              ),
              child: Row(
                children: [
                  const Icon(
                    KolaIcons.shieldCheckmarkOutline,
                    size: 18,
                    color: AppColors.greenDark,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      'Le QR contient uniquement votre numéro KOLA. Vérifiez le montant avant chaque transfert.',
                      style: AppTypography.caption.copyWith(fontSize: 9),
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _RechargeSheet extends StatefulWidget {
  const _RechargeSheet({required this.data});

  final KolaDataProvider data;

  @override
  State<_RechargeSheet> createState() => _RechargeSheetState();
}

class _RechargeSheetState extends State<_RechargeSheet> {
  final _wallets = WalletService();
  final _amount = TextEditingController();
  final _idempotency = IdempotencyKeyHolder();
  bool _sending = false;

  @override
  void dispose() {
    _amount.dispose();
    super.dispose();
  }

  Future<void> _confirm() async {
    final value = double.tryParse(_amount.text.replaceAll(RegExp(r'\D'), ''));
    if (value == null || value < 500) {
      _alert('Montant invalide', 'Le montant minimum est de 500 FCFA.');
      return;
    }
    if (value > 1000000) {
      _alert(
        'Plafond dépassé',
        'Le montant maximum par recharge est de 1 000 000 FCFA.',
      );
      return;
    }

    final confirmed = await confirmOperation(
      context,
      title: 'Confirmer la recharge',
      amount: '${money(value)} FCFA',
      details: [
        ('Paiement', 'Mobile Money ou carte, via GeniusPay'),
        ('Vers', 'Compte courant'),
      ],
      confirmLabel: 'Continuer',
    );
    if (!confirmed || !mounted) return;

    setState(() => _sending = true);
    // Même montant = même intention : un second appui rend le même lien,
    // pas un second paiement.
    final result = await _wallets.deposit(
      value,
      idempotencyKey: _idempotency.forIntent('deposit:$value'),
    );
    if (!mounted) return;
    setState(() => _sending = false);

    final checkoutUrl = result.data?.checkoutUrl;
    if (!result.success || checkoutUrl == null) {
      widget.data.notifyFailure(
        result.error?.message ?? 'Erreur serveur.',
        'CASH_IN',
      );
      Navigator.of(context).pop();
      return;
    }

    // Navigateur externe d'abord ; sans navigateur utilisable (émulateur,
    // appareil restreint), la WebView intégrée suffit pour payer.
    var opened = false;
    for (final mode in [
      LaunchMode.externalApplication,
      LaunchMode.inAppWebView,
    ]) {
      try {
        opened = await launchUrl(Uri.parse(checkoutUrl), mode: mode);
      } catch (e) {
        // MissingPluginException ici = appli pas recompilée depuis l'ajout
        // de url_launcher (un hot restart ne suffit pas).
        debugPrint('Ouverture du paiement en $mode impossible : $e');
      }
      if (opened) break;
    }
    if (!mounted) return;
    if (!opened) {
      _alert(
        'Page de paiement indisponible',
        'Impossible d’ouvrir le navigateur. Réessayez dans un instant.',
      );
      return;
    }
    _idempotency.reset();
    Navigator.of(context).pop();
    // Rien n'est crédité à ce stade : le dire, sinon le client croit son
    // compte rechargé alors que le paiement reste à faire.
    _alert(
      'Terminez le paiement',
      'Validez le paiement de ${money(value)} FCFA sur la page GeniusPay. '
          'Votre compte sera crédité dès la confirmation de l’opérateur.',
    );
  }

  void _alert(String title, String message) {
    showDialog<void>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(title, style: AppTypography.cardTitle),
        content: Text(message, style: AppTypography.small),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('OK'),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: EdgeInsets.only(
        bottom: MediaQuery.of(context).viewInsets.bottom,
      ),
      child: Container(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.of(context).size.height * 0.88,
        ),
        padding: const EdgeInsets.fromLTRB(22, 22, 22, 34),
        decoration: const BoxDecoration(
          color: AppColors.white,
          borderRadius: BorderRadius.vertical(
            top: Radius.circular(AppRadius.sheet),
          ),
        ),
        child: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              const SheetHeader(
                title: 'Recharger mon compte',
                subtitle: 'Recharge Mobile Money sans frais',
              ),
              const FieldLabel('Montant à ajouter'),
              Container(
                height: 50,
                padding: const EdgeInsets.symmetric(horizontal: 12),
                decoration: BoxDecoration(
                  borderRadius: BorderRadius.circular(11),
                  border: Border.all(color: AppColors.border),
                ),
                child: Row(
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _amount,
                        keyboardType: TextInputType.number,
                        inputFormatters: [
                          FilteringTextInputFormatter.digitsOnly,
                        ],
                        style: AppTypography.amount.copyWith(fontSize: 21),
                        decoration: const InputDecoration(
                          hintText: '0',
                          border: InputBorder.none,
                          enabledBorder: InputBorder.none,
                          focusedBorder: InputBorder.none,
                          filled: false,
                          isDense: true,
                          contentPadding: EdgeInsets.zero,
                        ),
                      ),
                    ),
                    Text(
                      'FCFA',
                      style: AppTypography.badge.copyWith(
                        fontSize: 11,
                        fontWeight: FontWeight.w800,
                        color: AppColors.yellowDark,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: AppSpacing.xs),
              Row(
                children: [
                  for (final value in [5000, 10000, 25000])
                    Expanded(
                      child: Padding(
                        padding: const EdgeInsets.only(right: 7),
                        child: GestureDetector(
                          onTap: () => _amount.text = '$value',
                          child: Container(
                            height: 34,
                            alignment: Alignment.center,
                            decoration: BoxDecoration(
                              color: AppColors.pale2,
                              borderRadius: BorderRadius.circular(17),
                            ),
                            child: Text(
                              '+${money(value)}',
                              style: AppTypography.badge.copyWith(fontSize: 10),
                            ),
                          ),
                        ),
                      ),
                    ),
                ],
              ),
              const SizedBox(height: AppSpacing.md),
              Container(
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(
                  color: AppColors.greenPale,
                  borderRadius: BorderRadius.circular(11),
                ),
                child: Row(
                  children: [
                    const Icon(
                      KolaIcons.shieldCheckmarkOutline,
                      size: 19,
                      color: AppColors.green,
                    ),
                    const SizedBox(width: 9),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'Frais KOLA : 0 FCFA',
                            style: AppTypography.smallBold.copyWith(
                              fontWeight: FontWeight.w800,
                              color: AppColors.greenDark,
                            ),
                          ),
                          const SizedBox(height: 3),
                          Text(
                            'Vous choisirez votre opérateur sur la page GeniusPay.',
                            style: AppTypography.caption.copyWith(fontSize: 9),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: AppSpacing.md),
              PrimaryButton(
                label: 'Continuer vers le paiement',
                loading: _sending,
                onPressed: _confirm,
              ),
            ],
          ),
        ),
      ),
    );
  }
}
