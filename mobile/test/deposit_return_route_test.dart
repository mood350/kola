import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile/app.dart';

void main() {
  testWidgets('le retour kola://app/depot affiche le statut du paiement', (
    tester,
  ) async {
    final navigator = GlobalKey<NavigatorState>();
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: navigator,
        home: const SizedBox(),
        onGenerateRoute: depositReturnRoute,
      ),
    );

    navigator.currentState!.pushNamed('/depot?statut=succes');
    await tester.pumpAndSettle();
    expect(find.text('Paiement transmis'), findsOneWidget);

    await tester.tap(find.text('OK'));
    await tester.pumpAndSettle();
    navigator.currentState!.pushNamed('/depot?statut=echec');
    await tester.pumpAndSettle();
    expect(find.text('Paiement non abouti'), findsOneWidget);

    expect(depositReturnRoute(const RouteSettings(name: '/autre')), isNull);
  });
}
